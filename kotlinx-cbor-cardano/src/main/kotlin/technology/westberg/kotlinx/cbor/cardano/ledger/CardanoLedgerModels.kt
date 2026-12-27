package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.*
import technology.westberg.kotlinx.cbor.model.*
import java.math.BigInteger
import java.util.Collections

/**
 * Era-typed Cardano block header hierarchy spanning Byron, TPraos (Shelley through Alonzo),
 * Praos (Babbage through Conway), and Dijkstra (Praos with Leios endorsement-block announcement).
 */
public sealed class CardanoBlockHeader {
    /** Cardano ledger era to which this block header belongs. */
    public abstract val era: CardanoEra

    /**
     * Era-specific slot number or Byron epoch-boundary slot index.
     *
     * For [ByronBlockHeader], computed as `epoch * 21_600L + relativeSlot`; for [ShelleyFamilyBlockHeader],
     * equals [ShelleyFamilyHeaderBody.slot].
     */
    public abstract val slotOrBoundaryIndex: Long

    /** Unsigned 64-bit view of [slotOrBoundaryIndex]. */
    @get:JvmName("getSlotOrBoundaryIndexU64")
    public val slotOrBoundaryIndexU64: ULong
        get() = slotOrBoundaryIndex.toULong()

    /** Lossless unsigned [BigInteger] view of [slotOrBoundaryIndex]. */
    public open val slotOrBoundaryIndexValue: BigInteger
        get() = ulongToBigInteger(slotOrBoundaryIndexU64)

    /**
     * Returns [slotOrBoundaryIndexValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit slot or boundary index in `0..Long.MAX_VALUE`.
     * @throws CborException If [slotOrBoundaryIndexValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun slotOrBoundaryIndexExactLong(): Long =
        uint64ExactLong(slotOrBoundaryIndexValue, "CardanoBlockHeader.slotOrBoundaryIndex")
}

/**
 * Byron main or epoch-boundary block header.
 *
 * @constructor Creates a Byron block header from raw 64-bit integer bits, defensively copying `prevBlockHash`.
 * @property protocolMagic Network protocol magic identifying the Byron chain (use [protocolMagicU64] or [protocolMagicValue] for unsigned access).
 * @param prevBlockHash 32-byte previous block header hash (defensively copied).
 * @property epoch Byron epoch number (use [epochU64] or [epochValue] for full unsigned `0..2^64 - 1` access).
 * @property relativeSlot Slot offset within [epoch] (`0` for epoch-boundary headers; use [relativeSlotU64] or [relativeSlotValue] for unsigned access).
 * @property chainDifficulty Byron chain difficulty value (use [chainDifficultyU64] or [chainDifficultyValue] for full unsigned `0..2^64 - 1` access).
 * @property isEpochBoundary `true` for a Byron epoch-boundary block (EBB) header, `false` for a main block header.
 */
public class ByronBlockHeader(
    public val protocolMagic: Long,
    prevBlockHash: ByteArray,
    public val epoch: Long,
    public val relativeSlot: Long,
    public val chainDifficulty: Long,
    public val isEpochBoundary: Boolean = false,
) : CardanoBlockHeader() {
    private val prevHashBytes = prevBlockHash.copyOf()

    /**
     * Creates a Byron block header from validated unsigned `0..2^64 - 1` [BigInteger] fields.
     *
     * @param protocolMagic Unsigned 64-bit network protocol magic (`0..2^64 - 1`).
     * @param prevBlockHash 32-byte previous block header hash (defensively copied).
     * @param epoch Unsigned 64-bit Byron epoch number (`0..2^64 - 1`).
     * @param relativeSlot Unsigned 64-bit slot offset within `epoch` (`0..2^64 - 1`).
     * @param chainDifficulty Unsigned 64-bit Byron chain difficulty (`0..2^64 - 1`).
     * @param isEpochBoundary `true` for a Byron epoch-boundary block (EBB) header, `false` for a main block header.
     * @throws CborException If any numeric parameter is negative or exceeds `2^64 - 1`.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        protocolMagic: BigInteger,
        prevBlockHash: ByteArray,
        epoch: BigInteger,
        relativeSlot: BigInteger,
        chainDifficulty: BigInteger,
        isEpochBoundary: Boolean = false,
    ) : this(
        protocolMagic = validateUint64BigInt(protocolMagic, "ByronBlockHeader.protocolMagic").toLong(),
        prevBlockHash = prevBlockHash,
        epoch = validateUint64BigInt(epoch, "ByronBlockHeader.epoch").toLong(),
        relativeSlot = validateUint64BigInt(relativeSlot, "ByronBlockHeader.relativeSlot").toLong(),
        chainDifficulty = validateUint64BigInt(chainDifficulty, "ByronBlockHeader.chainDifficulty").toLong(),
        isEpochBoundary = isEpochBoundary,
    )

    /** Always returns [CardanoEra.BYRON]. */
    override val era: CardanoEra
        get() = CardanoEra.BYRON

    /**
     * Linearized Byron slot index computed as `epoch * 21_600L + relativeSlot` (low 64 bits; see [slotOrBoundaryIndexValue] for arbitrary-precision unsigned value).
     */
    override val slotOrBoundaryIndex: Long
        get() = epoch * 21_600L + relativeSlot

    /**
     * Lossless arbitrary-precision linearized Byron slot index computed as `epochValue * 21_600 + relativeSlotValue`.
     */
    override val slotOrBoundaryIndexValue: BigInteger
        get() = epochValue.multiply(BigInteger.valueOf(21_600L)).add(relativeSlotValue)

    /** Unsigned 64-bit view of [protocolMagic]. */
    @get:JvmName("getProtocolMagicU64")
    public val protocolMagicU64: ULong
        get() = protocolMagic.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [protocolMagic]. */
    public val protocolMagicValue: BigInteger
        get() = ulongToBigInteger(protocolMagicU64)

    /** Unsigned 64-bit view of [epoch]. */
    @get:JvmName("getEpochU64")
    public val epochU64: ULong
        get() = epoch.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [epoch]. */
    public val epochValue: BigInteger
        get() = ulongToBigInteger(epochU64)

    /** Unsigned 64-bit view of [relativeSlot]. */
    @get:JvmName("getRelativeSlotU64")
    public val relativeSlotU64: ULong
        get() = relativeSlot.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [relativeSlot]. */
    public val relativeSlotValue: BigInteger
        get() = ulongToBigInteger(relativeSlotU64)

    /** Unsigned 64-bit view of [chainDifficulty]. */
    @get:JvmName("getChainDifficultyU64")
    public val chainDifficultyU64: ULong
        get() = chainDifficulty.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [chainDifficulty]. */
    public val chainDifficultyValue: BigInteger
        get() = ulongToBigInteger(chainDifficultyU64)

    /**
     * Returns [protocolMagicValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit protocol magic in `0..Long.MAX_VALUE`.
     * @throws CborException If [protocolMagicValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun protocolMagicExactLong(): Long = uint64ExactLong(protocolMagicValue, "ByronBlockHeader.protocolMagic")

    /**
     * Returns [epochValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit epoch in `0..Long.MAX_VALUE`.
     * @throws CborException If [epochValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun epochExactLong(): Long = uint64ExactLong(epochValue, "ByronBlockHeader.epoch")

    /**
     * Returns [relativeSlotValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit relative slot in `0..Long.MAX_VALUE`.
     * @throws CborException If [relativeSlotValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun relativeSlotExactLong(): Long = uint64ExactLong(relativeSlotValue, "ByronBlockHeader.relativeSlot")

    /**
     * Returns [chainDifficultyValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit chain difficulty in `0..Long.MAX_VALUE`.
     * @throws CborException If [chainDifficultyValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun chainDifficultyExactLong(): Long = uint64ExactLong(chainDifficultyValue, "ByronBlockHeader.chainDifficulty")

    /**
     * Returns a defensive copy of the 32-byte previous block header hash.
     *
     * @return Fresh copy of the previous block hash bytes.
     */
    public fun prevBlockHash(): ByteArray = prevHashBytes.copyOf()

    /**
     * Compares this header to [other] by [protocolMagic], [prevBlockHash] bytes, [epoch], [relativeSlot],
     * [chainDifficulty], and [isEpochBoundary].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [ByronBlockHeader] with identical field values and hash bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ByronBlockHeader) return false
        return protocolMagic == other.protocolMagic &&
            prevHashBytes.contentEquals(other.prevHashBytes) &&
            epoch == other.epoch &&
            relativeSlot == other.relativeSlot &&
            chainDifficulty == other.chainDifficulty &&
            isEpochBoundary == other.isEpochBoundary
    }

    /**
     * Computes a hash code consistent with [equals] over all [ByronBlockHeader] fields and previous block hash bytes.
     *
     * @return Hash code for this [ByronBlockHeader].
     */
    override fun hashCode(): Int {
        var result = protocolMagic.hashCode()
        result = 31 * result + prevHashBytes.contentHashCode()
        result = 31 * result + epoch.hashCode()
        result = 31 * result + relativeSlot.hashCode()
        result = 31 * result + chainDifficulty.hashCode()
        result = 31 * result + isEpochBoundary.hashCode()
        return result
    }

    /** Factory and decoding helpers for [ByronBlockHeader]. */
    public companion object {
        /**
         * Kotlin-only (`@JvmSynthetic`) factory creating a [ByronBlockHeader] from unsigned 64-bit [ULong] fields.
         *
         * @param protocolMagic Unsigned 64-bit network protocol magic.
         * @param prevBlockHash 32-byte previous block header hash (defensively copied).
         * @param epoch Unsigned 64-bit Byron epoch number.
         * @param relativeSlot Unsigned 64-bit slot offset within [epoch].
         * @param chainDifficulty Unsigned 64-bit Byron chain difficulty.
         * @param isEpochBoundary `true` for a Byron epoch-boundary block (EBB) header, `false` for a main block header.
         * @return Newly constructed [ByronBlockHeader].
         */
        @JvmSynthetic
        public operator fun invoke(
            protocolMagic: ULong,
            prevBlockHash: ByteArray,
            epoch: ULong,
            relativeSlot: ULong,
            chainDifficulty: ULong,
            isEpochBoundary: Boolean = false,
        ): ByronBlockHeader =
            ByronBlockHeader(
                protocolMagic = protocolMagic.toLong(),
                prevBlockHash = prevBlockHash,
                epoch = epoch.toLong(),
                relativeSlot = relativeSlot.toLong(),
                chainDifficulty = chainDifficulty.toLong(),
                isEpochBoundary = isEpochBoundary,
            )

        /**
         * Decodes a Byron main header `[protocol_magic, prev_block, body_proof, [slot_id, pubkey, difficulty, sig], extra]`
         * or EBB header `[protocol_magic, prev_block, body_proof, [epoch, difficulty], extra]`.
         *
         * @param item Parsed CBOR array representing a Byron main or epoch-boundary block header.
         * @param isEpochBoundary `true` to parse the 2-element EBB consensus tuple, or `false` for the 4-element main header tuple.
         * @return Decoded [ByronBlockHeader].
         * @throws CborException If [item] does not match the expected Byron header layout or field types.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            isEpochBoundary: Boolean = false,
        ): ByronBlockHeader {
            val arr = requireArray(item, "ByronBlockHeader", minSize = 5, maxSize = 5)
            val magic = requireUint(arr[0], "ByronBlockHeader.protocolMagic")
            val prevHash = requireBytes(arr[1], "ByronBlockHeader.prevBlockHash", expectedSize = 32)
            val consensus = requireArray(arr[3], "ByronBlockHeader.consensusData")
            return if (isEpochBoundary) {
                if (consensus.size != 2) {
                    throw CborException("Byron EBB consensusData expects 2 elements, got ${consensus.size}")
                }
                val epoch = requireUint(consensus[0], "ByronEbb.epoch")
                val diffArr = requireArray(consensus[1], "ByronEbb.difficulty", minSize = 1, maxSize = 1)
                val difficulty = requireUint(diffArr[0], "ByronEbb.difficulty[0]")
                ByronBlockHeader(magic, prevHash, epoch, 0L, difficulty, isEpochBoundary = true)
            } else {
                if (consensus.size != 4) {
                    throw CborException("Byron main header consensusData expects 4 elements, got ${consensus.size}")
                }
                val slotId = requireArray(consensus[0], "ByronHeader.slotId", minSize = 2, maxSize = 2)
                val epoch = requireUint(slotId[0], "ByronHeader.epoch")
                val slot = requireUint(slotId[1], "ByronHeader.slot")
                val diffArr = requireArray(consensus[2], "ByronHeader.difficulty", minSize = 1, maxSize = 1)
                val difficulty = requireUint(diffArr[0], "ByronHeader.difficulty[0]")
                ByronBlockHeader(magic, prevHash, epoch, slot, difficulty, isEpochBoundary = false)
            }
        }
    }
}

/**
 * Common header-body fields shared by TPraos (Shelley through Alonzo, 15-field tuple),
 * Praos (Babbage through Conway, 10-field tuple), and Dijkstra (12-field tuple adding
 * `header_version_info`, `block_body_contains_leios_cert`, and `eb_references_announcement`).
 *
 * @constructor Creates a Shelley-family header body, defensively copying all byte-array arguments.
 * @property era Cardano ledger era for this header body (Shelley through Dijkstra).
 * @property blockNumber Monotonically increasing block number (use [blockNumberU64] for unsigned 64-bit access).
 * @property slot Absolute slot number in which the block was minted (use [slotU64] for unsigned 64-bit access).
 * @param prevHash 32-byte previous block header hash, or `null` for the first block after genesis (defensively copied).
 * @param issuerVkey 32-byte block issuer cold verification key (defensively copied).
 * @param vrfVkey 32-byte VRF verification key (defensively copied).
 * @property blockBodySize Serialized block body byte size (use [blockBodySizeU64] for unsigned 64-bit access).
 * @param blockBodyHash 32-byte hash of the block body (defensively copied).
 * @property protocolMajor Protocol major version, or Dijkstra `highest_supported_major_version`.
 * @property protocolMinor Protocol minor version, or Dijkstra `self_reported_software_tag` (see [softwareTag]).
 * @property containsLeiosCert Dijkstra `block_body_contains_leios_cert` flag, or `null` for pre-Dijkstra eras.
 * @property ebReferencesAnnouncement Optional Dijkstra Leios endorsement-block announcement, or `null` when absent.
 */
public class ShelleyFamilyHeaderBody
    @JvmOverloads
    constructor(
        public val era: CardanoEra,
        public val blockNumber: Long,
        public val slot: Long,
        prevHash: ByteArray?,
        issuerVkey: ByteArray,
        vrfVkey: ByteArray,
        public val blockBodySize: Long,
        blockBodyHash: ByteArray,
        public val protocolMajor: Int,
        public val protocolMinor: Int,
        public val containsLeiosCert: Boolean? = null,
        public val ebReferencesAnnouncement: EbReferencesAnnouncement? = null,
    ) {
        private val prevHashBytes = prevHash?.copyOf()
        private val issuerBytes = issuerVkey.copyOf()
        private val vrfBytes = vrfVkey.copyOf()
        private val bodyHashBytes = blockBodyHash.copyOf()

        /**
         * Creates a Shelley-family header body from validated unsigned `0..2^64 - 1` [BigInteger] numeric fields.
         *
         * @param era Cardano ledger era for this header body (Shelley through Dijkstra).
         * @param blockNumber Unsigned 64-bit block number (`0..2^64 - 1`).
         * @param slot Unsigned 64-bit absolute slot number (`0..2^64 - 1`).
         * @param prevHash 32-byte previous block header hash, or `null` for the first block after genesis (defensively copied).
         * @param issuerVkey 32-byte block issuer cold verification key (defensively copied).
         * @param vrfVkey 32-byte VRF verification key (defensively copied).
         * @param blockBodySize Unsigned 64-bit serialized block body byte size (`0..2^64 - 1`).
         * @param blockBodyHash 32-byte hash of the block body (defensively copied).
         * @param protocolMajor Protocol major version, or Dijkstra `highest_supported_major_version`.
         * @param protocolMinor Protocol minor version, or Dijkstra `self_reported_software_tag` (see [softwareTag]).
         * @param containsLeiosCert Dijkstra `block_body_contains_leios_cert` flag, or `null` for pre-Dijkstra eras.
         * @param ebReferencesAnnouncement Optional Dijkstra Leios endorsement-block announcement, or `null` when absent.
         * @throws CborException If `blockNumber`, `slot`, or `blockBodySize` is negative or exceeds `2^64 - 1`.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public constructor(
            era: CardanoEra,
            blockNumber: BigInteger,
            slot: BigInteger,
            prevHash: ByteArray?,
            issuerVkey: ByteArray,
            vrfVkey: ByteArray,
            blockBodySize: BigInteger,
            blockBodyHash: ByteArray,
            protocolMajor: Int,
            protocolMinor: Int,
            containsLeiosCert: Boolean? = null,
            ebReferencesAnnouncement: EbReferencesAnnouncement? = null,
        ) : this(
            era = era,
            blockNumber = validateUint64BigInt(blockNumber, "ShelleyFamilyHeaderBody.blockNumber").toLong(),
            slot = validateUint64BigInt(slot, "ShelleyFamilyHeaderBody.slot").toLong(),
            prevHash = prevHash,
            issuerVkey = issuerVkey,
            vrfVkey = vrfVkey,
            blockBodySize = validateUint64BigInt(blockBodySize, "ShelleyFamilyHeaderBody.blockBodySize").toLong(),
            blockBodyHash = blockBodyHash,
            protocolMajor = protocolMajor,
            protocolMinor = protocolMinor,
            containsLeiosCert = containsLeiosCert,
            ebReferencesAnnouncement = ebReferencesAnnouncement,
        )

        /** Unsigned 64-bit view of [blockNumber]. */
        @get:JvmName("getBlockNumberU64")
        public val blockNumberU64: ULong
            get() = blockNumber.toULong()

        /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [blockNumber]. */
        public val blockNumberValue: BigInteger
            get() = ulongToBigInteger(blockNumberU64)

        /** Unsigned 64-bit view of [slot]. */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [slot]. */
        public val slotValue: BigInteger
            get() = ulongToBigInteger(slotU64)

        /** Unsigned 64-bit view of [blockBodySize]. */
        @get:JvmName("getBlockBodySizeU64")
        public val blockBodySizeU64: ULong
            get() = blockBodySize.toULong()

        /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [blockBodySize]. */
        public val blockBodySizeValue: BigInteger
            get() = ulongToBigInteger(blockBodySizeU64)

        /**
         * Returns [blockNumberValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
         *
         * @return Signed 64-bit block number in `0..Long.MAX_VALUE`.
         * @throws CborException If [blockNumberValue] exceeds `Long.MAX_VALUE`.
         */
        @Throws(CborException::class)
        public fun blockNumberExactLong(): Long = uint64ExactLong(blockNumberValue, "ShelleyFamilyHeaderBody.blockNumber")

        /**
         * Returns [slotValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
         *
         * @return Signed 64-bit slot in `0..Long.MAX_VALUE`.
         * @throws CborException If [slotValue] exceeds `Long.MAX_VALUE`.
         */
        @Throws(CborException::class)
        public fun slotExactLong(): Long = uint64ExactLong(slotValue, "ShelleyFamilyHeaderBody.slot")

        /**
         * Returns [blockBodySizeValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
         *
         * @return Signed 64-bit block body size in `0..Long.MAX_VALUE`.
         * @throws CborException If [blockBodySizeValue] exceeds `Long.MAX_VALUE`.
         */
        @Throws(CborException::class)
        public fun blockBodySizeExactLong(): Long = uint64ExactLong(blockBodySizeValue, "ShelleyFamilyHeaderBody.blockBodySize")

        /** Unsigned 32-bit view of `self_reported_software_tag` (Dijkstra `header_version_info[1]`) or [protocolMinor]. */
        public val softwareTag: Long
            get() = protocolMinor.toLong() and 0xffffffffL

        /**
         * Returns a defensive copy of the 32-byte previous block header hash, or `null` when absent.
         *
         * @return Fresh copy of the previous block hash bytes, or `null`.
         */
        public fun prevHash(): ByteArray? = prevHashBytes?.copyOf()

        /**
         * Returns a defensive copy of the 32-byte block issuer verification key.
         *
         * @return Fresh copy of the issuer verification key bytes.
         */
        public fun issuerVkey(): ByteArray = issuerBytes.copyOf()

        /**
         * Returns a defensive copy of the 32-byte VRF verification key.
         *
         * @return Fresh copy of the VRF verification key bytes.
         */
        public fun vrfVkey(): ByteArray = vrfBytes.copyOf()

        /**
         * Returns a defensive copy of the 32-byte block body hash.
         *
         * @return Fresh copy of the block body hash bytes.
         */
        public fun blockBodyHash(): ByteArray = bodyHashBytes.copyOf()

        /**
         * Compares this header body to [other] across all Shelley-family fields, using content equality for hash and key byte arrays.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [ShelleyFamilyHeaderBody] with equal fields and byte contents, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ShelleyFamilyHeaderBody) return false
            val prevMatches =
                when {
                    prevHashBytes == null && other.prevHashBytes == null -> true
                    prevHashBytes != null && other.prevHashBytes != null -> prevHashBytes.contentEquals(other.prevHashBytes)
                    else -> false
                }
            return era == other.era &&
                blockNumber == other.blockNumber &&
                slot == other.slot &&
                prevMatches &&
                issuerBytes.contentEquals(other.issuerBytes) &&
                vrfBytes.contentEquals(other.vrfBytes) &&
                blockBodySize == other.blockBodySize &&
                bodyHashBytes.contentEquals(other.bodyHashBytes) &&
                protocolMajor == other.protocolMajor &&
                protocolMinor == other.protocolMinor &&
                containsLeiosCert == other.containsLeiosCert &&
                ebReferencesAnnouncement == other.ebReferencesAnnouncement
        }

        /**
         * Computes a hash code consistent with [equals] over all [ShelleyFamilyHeaderBody] fields and byte arrays.
         *
         * @return Hash code for this [ShelleyFamilyHeaderBody].
         */
        override fun hashCode(): Int {
            var result = era.hashCode()
            result = 31 * result + blockNumber.hashCode()
            result = 31 * result + slot.hashCode()
            result = 31 * result + (prevHashBytes?.contentHashCode() ?: 0)
            result = 31 * result + issuerBytes.contentHashCode()
            result = 31 * result + vrfBytes.contentHashCode()
            result = 31 * result + blockBodySize.hashCode()
            result = 31 * result + bodyHashBytes.contentHashCode()
            result = 31 * result + protocolMajor
            result = 31 * result + protocolMinor
            result = 31 * result + (containsLeiosCert?.hashCode() ?: 0)
            result = 31 * result + (ebReferencesAnnouncement?.hashCode() ?: 0)
            return result
        }

        /** Factory and decoding helpers for [ShelleyFamilyHeaderBody]. */
        public companion object {
            /**
             * Kotlin-only (`@JvmSynthetic`) factory creating a [ShelleyFamilyHeaderBody] from unsigned 64-bit [ULong] fields.
             *
             * @param era Cardano ledger era for this header body (Shelley through Dijkstra).
             * @param blockNumber Unsigned 64-bit block number.
             * @param slot Unsigned 64-bit absolute slot number.
             * @param prevHash 32-byte previous block header hash, or `null` for the first block after genesis (defensively copied).
             * @param issuerVkey 32-byte block issuer cold verification key (defensively copied).
             * @param vrfVkey 32-byte VRF verification key (defensively copied).
             * @param blockBodySize Unsigned 64-bit serialized block body byte size.
             * @param blockBodyHash 32-byte hash of the block body (defensively copied).
             * @param protocolMajor Protocol major version, or Dijkstra `highest_supported_major_version`.
             * @param protocolMinor Protocol minor version, or Dijkstra `self_reported_software_tag` (see [softwareTag]).
             * @param containsLeiosCert Dijkstra `block_body_contains_leios_cert` flag, or `null` for pre-Dijkstra eras.
             * @param ebReferencesAnnouncement Optional Dijkstra Leios endorsement-block announcement, or `null` when absent.
             * @return Newly constructed [ShelleyFamilyHeaderBody].
             */
            @JvmSynthetic
            public operator fun invoke(
                era: CardanoEra,
                blockNumber: ULong,
                slot: ULong,
                prevHash: ByteArray?,
                issuerVkey: ByteArray,
                vrfVkey: ByteArray,
                blockBodySize: ULong,
                blockBodyHash: ByteArray,
                protocolMajor: Int,
                protocolMinor: Int,
                containsLeiosCert: Boolean? = null,
                ebReferencesAnnouncement: EbReferencesAnnouncement? = null,
            ): ShelleyFamilyHeaderBody =
                ShelleyFamilyHeaderBody(
                    era = era,
                    blockNumber = blockNumber.toLong(),
                    slot = slot.toLong(),
                    prevHash = prevHash,
                    issuerVkey = issuerVkey,
                    vrfVkey = vrfVkey,
                    blockBodySize = blockBodySize.toLong(),
                    blockBodyHash = blockBodyHash,
                    protocolMajor = protocolMajor,
                    protocolMinor = protocolMinor,
                    containsLeiosCert = containsLeiosCert,
                    ebReferencesAnnouncement = ebReferencesAnnouncement,
                )

            /**
             * Decodes a Shelley through Dijkstra `header_body` CBOR array under [era] rules.
             *
             * Expects 15 elements for Shelley through Alonzo, 10 elements for Babbage and Conway,
             * and 12 elements for Dijkstra.
             *
             * @param item Parsed CBOR array representing `header_body`.
             * @param era Target Shelley-family ledger era (must not be [CardanoEra.BYRON]).
             * @return Decoded [ShelleyFamilyHeaderBody].
             * @throws IllegalArgumentException If [era] is [CardanoEra.BYRON].
             * @throws CborException If [item] does not match the expected arity or field constraints for [era].
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra,
            ): ShelleyFamilyHeaderBody {
                require(era != CardanoEra.BYRON) { "Use ByronBlockHeader for BYRON era" }
                val expectedArity =
                    when {
                        era >= CardanoEra.DIJKSTRA -> 12
                        era >= CardanoEra.BABBAGE -> 10
                        else -> 15
                    }
                val arr = requireArray(item, "$era HeaderBody", minSize = expectedArity, maxSize = expectedArity)
                val blockNo = requireUint(arr[0], "HeaderBody.blockNumber")
                val slot = requireUint(arr[1], "HeaderBody.slot")
                val prevHash =
                    when (val prev = arr[2]) {
                        is CborSimpleValue -> {
                            if (!isCborNull(prev)) {
                                throw CborException("HeaderBody.prevHash simple value must be untagged null, got $prev")
                            }
                            null
                        }
                        is CborByteString -> {
                            val bytes = requireBytes(prev, "HeaderBody.prevHash")
                            if (bytes.isEmpty()) null else bytes.also { checkHashSize(it, 32, "HeaderBody.prevHash") }
                        }
                        else -> throw CborException("Invalid HeaderBody.prevHash: $prev")
                    }
                val issuerVkey = requireBytes(arr[3], "HeaderBody.issuerVkey", expectedSize = 32)
                val vrfVkey = requireBytes(arr[4], "HeaderBody.vrfVkey", expectedSize = 32)
                return when {
                    era >= CardanoEra.DIJKSTRA -> {
                        // Dijkstra: [blockNo, slot, prevHash, issuerVkey, vrfVkey, vrfResult, bodySize, bodyHash, opCert, versionInfo, containsLeiosCert, ebAnnouncement]
                        val vrfCert = requireArray(arr[5], "DijkstraHeaderBody.vrfResult", minSize = 2, maxSize = 2)
                        requireBytes(vrfCert[0], "DijkstraHeaderBody.vrfResult.output", expectedSize = 64)
                        requireBytes(vrfCert[1], "DijkstraHeaderBody.vrfResult.proof", expectedSize = 80)
                        val bodySize = requireUint32(arr[6], "DijkstraHeaderBody.blockBodySize")
                        val bodyHash = requireBytes(arr[7], "DijkstraHeaderBody.blockBodyHash", expectedSize = 32)
                        requireArray(arr[8], "DijkstraHeaderBody.operationalCert", minSize = 4, maxSize = 4)
                        val verInfo = requireArray(arr[9], "DijkstraHeaderBody.headerVersionInfo", minSize = 2, maxSize = 2)
                        val highestMajor =
                            requireBoundedInt(verInfo[0], 0, Int.MAX_VALUE, "DijkstraHeaderBody.highestSupportedMajorVersion")
                        val softwareTag = requireUint32(verInfo[1], "DijkstraHeaderBody.selfReportedSoftwareTag").toInt()
                        val hasLeiosCert = requireBool(arr[10], "DijkstraHeaderBody.blockBodyContainsLeiosCert")
                        val ebAnn = if (isCborNull(arr[11])) null else EbReferencesAnnouncement.fromDataItem(arr[11])
                        ShelleyFamilyHeaderBody(
                            era = era,
                            blockNumber = blockNo,
                            slot = slot,
                            prevHash = prevHash,
                            issuerVkey = issuerVkey,
                            vrfVkey = vrfVkey,
                            blockBodySize = bodySize,
                            blockBodyHash = bodyHash,
                            protocolMajor = highestMajor,
                            protocolMinor = softwareTag,
                            containsLeiosCert = hasLeiosCert,
                            ebReferencesAnnouncement = ebAnn,
                        )
                    }
                    era >= CardanoEra.BABBAGE -> {
                        // Praos (Babbage / Conway): [blockNo, slot, prevHash, issuerVkey, vrfVkey, vrfResult, bodySize, bodyHash, opCert, protoVersion]
                        val vrfCert = requireArray(arr[5], "PraosHeaderBody.vrfResult", minSize = 2, maxSize = 2)
                        requireBytes(vrfCert[0], "PraosHeaderBody.vrfResult.output")
                        requireBytes(vrfCert[1], "PraosHeaderBody.vrfResult.proof", expectedSize = 80)
                        val bodySize = requireUint(arr[6], "PraosHeaderBody.blockBodySize")
                        val bodyHash = requireBytes(arr[7], "PraosHeaderBody.blockBodyHash", expectedSize = 32)
                        requireArray(arr[8], "PraosHeaderBody.operationalCert", minSize = 4, maxSize = 4)
                        val protoVer = requireArray(arr[9], "PraosHeaderBody.protocolVersion", minSize = 2, maxSize = 2)
                        val major = requireBoundedInt(protoVer[0], 0, Int.MAX_VALUE, "PraosHeaderBody.protoMajor")
                        val minor = requireBoundedInt(protoVer[1], 0, Int.MAX_VALUE, "PraosHeaderBody.protoMinor")
                        ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                    }
                    else -> {
                        // TPraos (Shelley..Alonzo): 15-element flat tuple
                        requireArray(arr[5], "TpraosHeaderBody.nonceVrf", minSize = 2, maxSize = 2)
                        requireArray(arr[6], "TpraosHeaderBody.leaderVrf", minSize = 2, maxSize = 2)
                        val bodySize = requireUint(arr[7], "TpraosHeaderBody.blockBodySize")
                        val bodyHash = requireBytes(arr[8], "TpraosHeaderBody.blockBodyHash", expectedSize = 32)
                        val major = requireBoundedInt(arr[13], 0, Int.MAX_VALUE, "TpraosHeaderBody.protoMajor")
                        val minor = requireBoundedInt(arr[14], 0, Int.MAX_VALUE, "TpraosHeaderBody.protoMinor")
                        ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                    }
                }
            }
        }
    }

/**
 * Shelley through Dijkstra block header `[header_body, body_signature]` retaining the exact [KeepRaw] slice
 * of `header_body` so callers can verify KES signatures externally.
 *
 * @constructor Creates a Shelley-family block header, defensively copying `kesSignature`.
 * @property era Cardano ledger era for this header (Shelley through Dijkstra).
 * @property headerBody Decoded header body wrapped in [KeepRaw] to preserve its exact wire bytes.
 * @param kesSignature Raw KES body signature bytes (defensively copied).
 */
public class ShelleyFamilyBlockHeader(
    override val era: CardanoEra,
    public val headerBody: KeepRaw<ShelleyFamilyHeaderBody>,
    kesSignature: ByteArray,
) : CardanoBlockHeader() {
    private val kesSigBytes = kesSignature.copyOf()

    /** Absolute slot number from [headerBody] (`headerBody.value.slot`). */
    override val slotOrBoundaryIndex: Long
        get() = headerBody.value.slot

    /**
     * Returns a defensive copy of the KES `body_signature` bytes.
     *
     * @return Fresh copy of the KES signature bytes.
     */
    public fun kesSignature(): ByteArray = kesSigBytes.copyOf()

    /**
     * Compares this block header to [other] by [era], [headerBody], and [kesSignature] bytes.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [ShelleyFamilyBlockHeader] with equal fields and KES signature bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ShelleyFamilyBlockHeader) return false
        return era == other.era &&
            headerBody == other.headerBody &&
            kesSigBytes.contentEquals(other.kesSigBytes)
    }

    /**
     * Computes a hash code consistent with [equals] over [era], [headerBody], and KES signature bytes.
     *
     * @return Hash code for this [ShelleyFamilyBlockHeader].
     */
    override fun hashCode(): Int {
        var result = era.hashCode()
        result = 31 * result + headerBody.hashCode()
        result = 31 * result + kesSigBytes.contentHashCode()
        return result
    }

    /** Factory and decoding helpers for [ShelleyFamilyBlockHeader]. */
    public companion object {
        /**
         * Decodes a Shelley through Dijkstra `[header_body, body_signature]` CBOR array under [era] rules.
         *
         * @param item Parsed 2-element CBOR array containing `header_body` and `body_signature`.
         * @param era Target Shelley-family ledger era (must not be [CardanoEra.BYRON]).
         * @return Decoded [ShelleyFamilyBlockHeader] with [ShelleyFamilyBlockHeader.headerBody] preserved in [KeepRaw].
         * @throws IllegalArgumentException If [era] is [CardanoEra.BYRON].
         * @throws CborException If [item] is not a valid 2-element block header for [era].
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra,
        ): ShelleyFamilyBlockHeader {
            val arr = requireArray(item, "$era BlockHeader", minSize = 2, maxSize = 2)
            val bodyKeepRaw = KeepRaw.fromDataItem(arr[0], era) { ShelleyFamilyHeaderBody.fromDataItem(it, era) }
            val kesSig = requireBytes(arr[1], "$era BlockHeader.kesSignature")
            return ShelleyFamilyBlockHeader(era, bodyKeepRaw, kesSig)
        }
    }
}

/**
 * CBOR wire envelope for Ouroboros HardForkCombinator multi-era ChainSync headers
 * (`[era_id, header_or_tag24]`), preserving the exact [KeepRaw] wire slice of the era-specific block
 * header so callers can compute block digests externally.
 *
 * @constructor Creates a multi-era header envelope pairing [era] with its wire-preserving [header].
 * @property era Cardano ledger era identified by the envelope's `era_id`.
 * @property header Decoded block header wrapped in [KeepRaw] to retain its exact wire CBOR bytes.
 */
public class MultiEraHeaderEnvelope(
    public val era: CardanoEra,
    public val header: KeepRaw<CardanoBlockHeader>,
) {
    /**
     * Compares this envelope to [other] by [era] and [header].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [MultiEraHeaderEnvelope] with equal [era] and [header], or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (other is MultiEraHeaderEnvelope && era == other.era && header == other.header)

    /**
     * Computes a hash code consistent with [equals] from [era] and [header].
     *
     * @return Hash code for this [MultiEraHeaderEnvelope].
     */
    override fun hashCode(): Int = 31 * era.hashCode() + header.hashCode()

    /** Factory and decoding helpers for [MultiEraHeaderEnvelope]. */
    public companion object {
        /**
         * Decodes a complete multi-era header envelope from [bytes] using [CardanoEra.BYRON] outer decoder settings
         * and the detected era's decoder rules for the embedded header payload.
         *
         * @param bytes Complete CBOR-encoded `[era_id, header_or_tag24]` envelope bytes.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If [bytes] is malformed, has trailing data, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(bytes: ByteArray): MultiEraHeaderEnvelope =
            decode(bytes, CardanoEra.BYRON.decoderConfig)

        /**
         * Decodes a complete multi-era header envelope from [bytes] under explicit [config] and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded `[era_id, header_or_tag24]` envelope bytes.
         * @param config Custom [CborDecoderConfig] applied to both the outer envelope and embedded header.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * contains an unknown era ID, or fails header validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope = CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(bytes, config, maxMessageBytes)

        /**
         * Decodes a complete multi-era header envelope from [buffer] using [CardanoEra.BYRON] outer decoder settings,
         * advancing the buffer position to its limit.
         *
         * @param buffer Readable buffer containing a complete `[era_id, header_or_tag24]` envelope.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If [buffer] is malformed, has trailing data, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(buffer: LongByteBuffer): MultiEraHeaderEnvelope =
            decode(buffer, CardanoEra.BYRON.decoderConfig)

        /**
         * Decodes a complete multi-era header envelope from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position to its limit.
         *
         * @param buffer Readable buffer containing a complete `[era_id, header_or_tag24]` envelope.
         * @param config Custom [CborDecoderConfig] applied to both the outer envelope and embedded header.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * contains an unknown era ID, or fails header validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope = CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(buffer, config, maxMessageBytes)

        /**
         * Decodes the first multi-era header envelope from [bytes], ignoring any trailing bytes after the envelope.
         *
         * @param bytes CBOR bytes starting with a `[era_id, header_or_tag24]` envelope.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If the leading envelope is malformed, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(bytes: ByteArray): MultiEraHeaderEnvelope =
            decodeFirst(bytes, CardanoEra.BYRON.decoderConfig)

        /**
         * Decodes the first multi-era header envelope from [bytes] under explicit [config] and [maxMessageBytes],
         * ignoring any trailing bytes after the envelope.
         *
         * @param bytes CBOR bytes starting with a `[era_id, header_or_tag24]` envelope.
         * @param config Custom [CborDecoderConfig] applied to both the outer envelope and embedded header.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If the envelope exceeds [maxMessageBytes], is malformed, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope =
            CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(
                bytes = bytes,
                customConfig = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first multi-era header envelope from [buffer], advancing the buffer position past the
         * consumed envelope while leaving any trailing bytes unread.
         *
         * @param buffer Readable buffer starting with a `[era_id, header_or_tag24]` envelope.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If the leading envelope is malformed, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): MultiEraHeaderEnvelope =
            decodeFirst(buffer, CardanoEra.BYRON.decoderConfig)

        /**
         * Decodes the first multi-era header envelope from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position past the consumed envelope while leaving any trailing bytes unread.
         *
         * @param buffer Readable buffer starting with a `[era_id, header_or_tag24]` envelope.
         * @param config Custom [CborDecoderConfig] applied to both the outer envelope and embedded header.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If the envelope exceeds [maxMessageBytes], is malformed, contains an unknown era ID,
         * or fails header validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope =
            CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(
                buffer = buffer,
                customConfig = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes a multi-era header envelope from a parsed [CborDataItem].
         *
         * Supports both inline headers and CBOR Tag 24 (`#6.24`) embedded header byte strings, including
         * Byron EBB and main header prefix tuples.
         *
         * @param item Parsed 2-element CBOR array `[era_id, header_or_tag24]`.
         * @return Decoded [MultiEraHeaderEnvelope].
         * @throws CborException If [item], its `era_id`, or the embedded block header is malformed or unrecognized.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): MultiEraHeaderEnvelope =
            fromDataItem(item, customConfig = null, maxMessageBytes = Long.MAX_VALUE)

        private fun fromDataItem(
            item: CborDataItem,
            customConfig: CborDecoderConfig?,
            maxMessageBytes: Long,
        ): MultiEraHeaderEnvelope {
            val outer = requireArray(item, "MultiEraHeaderEnvelope", minSize = 2, maxSize = 2)
            val eraTag = requireBoundedInt(outer[0], 0, Int.MAX_VALUE, "MultiEraHeaderEnvelope.eraTag")
            if (eraTag == 0) {
                // Byron N2N ChainSync wrapped header: [0, [[variant, subtag], #6.24(header_bytes)]] or [0, #6.24(header_bytes)]
                val second = outer[1]
                val (isEbb, embeddedItem) =
                    if (second is CborArray && second.tag == null && second.size == 2) {
                        val prefix = requireArray(second[0], "ByronHeaderPrefix", minSize = 1, maxSize = 2)
                        val variant = requireBoundedInt(prefix[0], 0, 1, "ByronHeaderPrefix.variant")
                        (variant == 0) to second[1]
                    } else {
                        false to second
                    }
                val byronConfig = customConfig ?: CardanoEra.BYRON.decoderConfig
                val byronMax = minOf(maxMessageBytes, byronConfig.streamConstraints.maxDocumentBytes)
                val rawHeader =
                    if (embeddedItem.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                        KeepRaw.decodeEmbeddedTag24(embeddedItem, byronConfig, CardanoEra.BYRON, byronMax) {
                            ByronBlockHeader.fromDataItem(it, isEpochBoundary = isEbb)
                        }
                    } else {
                        KeepRaw.fromDataItem(embeddedItem, CardanoEra.BYRON) {
                            ByronBlockHeader.fromDataItem(it, isEpochBoundary = isEbb)
                        }
                    }
                return MultiEraHeaderEnvelope(CardanoEra.BYRON, rawHeader)
            }

            val era =
                try {
                    CardanoEra.fromEraId(eraTag)
                } catch (e: IllegalArgumentException) {
                    throw CborException(e.message ?: "Unknown Cardano era ID: $eraTag", cause = e)
                }
            val payload = outer[1]
            val eraConfig = customConfig ?: era.decoderConfig
            val eraMax = minOf(maxMessageBytes, eraConfig.streamConstraints.maxDocumentBytes)
            val rawHeader: KeepRaw<CardanoBlockHeader> =
                if (payload.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                    KeepRaw.decodeEmbeddedTag24(payload, eraConfig, era, eraMax) { ShelleyFamilyBlockHeader.fromDataItem(it, era) }
                } else {
                    KeepRaw.fromDataItem(payload, era) { ShelleyFamilyBlockHeader.fromDataItem(it, era) }
                }
            return MultiEraHeaderEnvelope(era, rawHeader)
        }
    }
}

/**
 * Cardano UTxO transaction input `[transaction_id, index]`.
 */
public class CardanoTxInput private constructor(
    private val hashBytes: ByteArray,
    rawIndexBits: Long,
    @Suppress("UNUSED_PARAMETER")
    unsignedMarker: Boolean,
) {
    /** Signed 64-bit representation of the output index (`0` through `2^32 - 1`). */
    public val index: Long = rawIndexBits

    /** Unsigned 64-bit view of the output index (`0` through `2^32 - 1`). */
    @get:JvmName("getIndexU64")
    public val indexU64: ULong
        get() = index.toULong()

    init {
        checkHashSize(hashBytes, 32, "CardanoTxInput.txHash")
    }

    /**
     * Creates a [CardanoTxInput] from a 32-byte transaction hash and bounded `uint32` output `index` (`0..4294967295`).
     *
     * @param txHash 32-byte transaction ID hash (defensively copied).
     * @param index Output index within the referenced transaction (`0..4294967295`).
     * @throws CborException If `txHash.size != 32` or `index` is outside `0..4294967295`.
     */
    @Throws(CborException::class)
    public constructor(
        txHash: ByteArray,
        index: Long,
    ) : this(
        txHash.copyOf(),
        run {
            if (index < 0L || index > MAX_UINT32) {
                throw CborException("CardanoTxInput.index expected uint32 (0..$MAX_UINT32), got $index")
            }
            index
        },
        true,
    )

    /**
     * Returns a defensive copy of the 32-byte referenced transaction hash.
     *
     * @return Fresh copy of the 32-byte transaction ID.
     */
    public fun txHash(): ByteArray = hashBytes.copyOf()

    /**
     * Converts this input into its canonical 2-element CBOR array `[transaction_id, index]`.
     *
     * @return CBOR array representing this transaction input.
     */
    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborByteString(LongByteBuffer.wrap(hashBytes.copyOf())),
                CborInteger(indexU64),
            ),
        )

    /**
     * Compares this transaction input to [other] by [txHash] bytes and [index].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoTxInput] with identical hash bytes and output index, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxInput) return false
        return index == other.index && hashBytes.contentEquals(other.hashBytes)
    }

    /**
     * Computes a hash code consistent with [equals] from the transaction hash bytes and [index].
     *
     * @return Hash code for this [CardanoTxInput].
     */
    override fun hashCode(): Int = 31 * hashBytes.contentHashCode() + index.hashCode()

    /**
     * Returns a string representation formatted with the lowercase hex transaction hash and [indexU64].
     *
     * @return Human-readable representation of this [CardanoTxInput].
     */
    override fun toString(): String = "CardanoTxInput(${hashBytes.toHexString()}#$indexU64)"

    /** Factory and decoding helpers for [CardanoTxInput]. */
    public companion object {
        /**
         * Kotlin-only (`@JvmSynthetic`) factory creating a [CardanoTxInput] with a bounded `uint32` unsigned [index].
         *
         * @param txHash 32-byte transaction ID hash (defensively copied).
         * @param index Unsigned output index (`0..4294967295`).
         * @return Newly constructed [CardanoTxInput].
         * @throws CborException If `txHash.size != 32` or `index` exceeds `4294967295`.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public operator fun invoke(
            txHash: ByteArray,
            index: ULong,
        ): CardanoTxInput {
            if (index > MAX_UINT32.toULong()) {
                throw CborException("CardanoTxInput.index expected uint32 (0..$MAX_UINT32), got $index")
            }
            return CardanoTxInput(txHash.copyOf(), index.toLong(), true)
        }

        @JvmSynthetic
        internal fun trusted(
            ownedTxHash: ByteArray,
            rawIndexBits: Long,
        ): CardanoTxInput = CardanoTxInput(ownedTxHash, rawIndexBits, true)

        /**
         * Decodes a `[transaction_id, index]` CBOR array into a [CardanoTxInput].
         *
         * @param item Parsed 2-element CBOR array containing a 32-byte hash and an unsigned `uint32` index (`0..4294967295`).
         * @return Decoded [CardanoTxInput].
         * @throws CborException If [item] is not a valid 2-element transaction input or `index` is out of `uint32` bounds.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): CardanoTxInput {
            val arr = requireArray(item, "CardanoTxInput", minSize = 2, maxSize = 2)
            val txHash = requireBytes(arr[0], "CardanoTxInput.txHash", expectedSize = 32)
            val ix = requireUint32(arr[1], "CardanoTxInput.index")
            return CardanoTxInput(txHash, ix, true)
        }
    }
}

/**
 * Babbage through Dijkstra `datum_option = [0, $hash32 // 1, #6.24(bytes .cbor plutus_data)]`.
 */
public sealed class DatumOption {
    /**
     * Datum hash reference variant `[0, $hash32]`.
     */
    public class Hash private constructor(
        private val hashBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : DatumOption() {
        /**
         * Creates a datum hash option from a 32-byte hash.
         *
         * @param hash 32-byte datum hash (defensively copied).
         * @throws CborException If `hash.size != 32`.
         */
        @Throws(CborException::class)
        public constructor(hash: ByteArray) : this(hash.copyOf(), true)

        init {
            checkHashSize(hashBytes, 32, "DatumOption.Hash")
        }

        /**
         * Returns a defensive copy of the 32-byte datum hash.
         *
         * @return Fresh copy of the datum hash bytes.
         */
        public fun hash(): ByteArray = hashBytes.copyOf()

        /**
         * Compares this datum hash option to [other] by [hash] byte content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Hash] with identical 32-byte hash contents, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is Hash && hashBytes.contentEquals(other.hashBytes))

        /**
         * Computes a content hash code over the 32-byte datum hash.
         *
         * @return Hash code for this [Hash].
         */
        override fun hashCode(): Int = hashBytes.contentHashCode()

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedHash: ByteArray): Hash = Hash(ownedHash, true)
        }
    }

    /**
     * Inline datum variant `[1, #6.24(bytes .cbor plutus_data)]`.
     *
     * @constructor Creates an inline datum option retaining the exact wire slice of [data].
     * @property data Decoded [PlutusData] wrapped in [KeepRaw] to preserve its exact CBOR bytes.
     */
    public class Inline(public val data: KeepRaw<PlutusData>) : DatumOption() {
        /**
         * Compares this inline datum option to [other] by its [data] wrapper.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [Inline] with equal [data], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is Inline && data == other.data)

        /**
         * Computes a hash code from [data].
         *
         * @return Hash code for this [Inline].
         */
        override fun hashCode(): Int = data.hashCode()
    }

    /** Factory and decoding helpers for [DatumOption]. */
    public companion object {
        /**
         * Decodes a Babbage through Dijkstra `datum_option` CBOR array under [era] rules.
         *
         * @param item Parsed 2-element CBOR array `[0, hash32]` or `[1, #6.24(plutus_data)]`.
         * @param era Target ledger era governing embedded [PlutusData] decoding (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [DatumOption] ([Hash] or [Inline]).
         * @throws CborException If [item] does not match a valid datum option variant.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): DatumOption = CardanoStreamDecoders.decodeDatumOptionSinglePass(item, era)
    }
}

/**
 * Cardano transaction output supporting both legacy Shelley through Alonzo array outputs
 * `[address, amount, datum_hash?]` and Babbage through Dijkstra map outputs
 * `{0: address, 1: amount, 2?: datum_option, 3?: script_ref}`, retaining `multiasset` CBOR maps
 * and raw map entries without loss.
 *
 * @property lovelace Validated unsigned 64-bit coin amount in lovelace (`0` through `2^64 - 1`; see [lovelaceExactLong] and [lovelaceU64]).
 * @property datumOption Optional datum hash or inline datum attached to the output, or `null` when absent.
 * @property scriptRef Optional Tag 24 reference script payload preserved in [KeepRaw], or `null` when absent.
 * @property multiAsset Optional multi-asset CBOR map when the output uses a `[coin, multiasset]` value (including an empty `{}` map in `Mary` through `Conway`), or `null` for coin-only outputs.
 * @property typedMultiAsset Optional typed [CardanoMultiAsset] view corresponding to [multiAsset] (empty when wire `multiAsset` is `{}` in `Mary` through `Conway`), or `null` for coin-only outputs.
 */
public class CardanoTxOutput private constructor(
    private val addressBytes: ByteArray,
    public val lovelace: BigInteger,
    public val datumOption: DatumOption?,
    public val scriptRef: KeepRaw<CborDataItem>?,
    public val multiAsset: CborMap?,
    public val typedMultiAsset: CardanoMultiAsset?,
    /** All integer-keyed CBOR map entries when decoded from a post-Alonzo map output (empty for legacy array outputs). */
    public val rawFields: Map<Long, CborDataItem>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a [CardanoTxOutput] from a validated `0..2^64 - 1` [BigInteger] `lovelace` amount, defensively copying `address`
     * and wrapping `rawFields` in an unmodifiable map.
     *
     * @param address Raw Cardano address bytes (defensively copied).
     * @param lovelace Lovelace coin amount (`0` through `2^64 - 1`).
     * @param datumOption Optional datum hash or inline datum.
     * @param scriptRef Optional Tag 24 reference script payload preserved in [KeepRaw].
     * @param multiAsset Optional multi-asset CBOR map for native tokens.
     * @param rawFields Integer-keyed map entries from a post-Alonzo map output (defaults to empty).
     * @throws CborException If `lovelace` is negative or exceeds `2^64 - 1`.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        address: ByteArray,
        lovelace: BigInteger,
        datumOption: DatumOption? = null,
        scriptRef: KeepRaw<CborDataItem>? = null,
        multiAsset: CborMap? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        addressBytes = address.copyOf(),
        lovelace = validateUint64BigInt(lovelace, "CardanoTxOutput.lovelace"),
        datumOption = datumOption,
        scriptRef = scriptRef,
        multiAsset = multiAsset,
        typedMultiAsset = multiAsset?.let { runCatching { CardanoMultiAsset.fromDataItem(it) }.getOrNull() },
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /**
     * Creates a [CardanoTxOutput] from a non-negative `Long` `lovelace` amount, defensively copying `address`
     * and wrapping `rawFields` in an unmodifiable map.
     *
     * @param address Raw Cardano address bytes (defensively copied).
     * @param lovelace Non-negative lovelace coin amount (`0` through `Long.MAX_VALUE`).
     * @param datumOption Optional datum hash or inline datum.
     * @param scriptRef Optional Tag 24 reference script payload preserved in [KeepRaw].
     * @param multiAsset Optional multi-asset CBOR map for native tokens.
     * @param rawFields Integer-keyed map entries from a post-Alonzo map output (defaults to empty).
     * @throws CborException If `lovelace < 0`.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        address: ByteArray,
        lovelace: Long,
        datumOption: DatumOption? = null,
        scriptRef: KeepRaw<CborDataItem>? = null,
        multiAsset: CborMap? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        address = address,
        lovelace = nonNegativeLongToBigInt(lovelace, "CardanoTxOutput.lovelace"),
        datumOption = datumOption,
        scriptRef = scriptRef,
        multiAsset = multiAsset,
        rawFields = rawFields,
    )

    /**
     * Creates a [CardanoTxOutput] with an explicit [CardanoMultiAsset] model alongside `multiAsset`.
     *
     * @param address Raw Cardano address bytes (defensively copied).
     * @param lovelace Non-negative lovelace coin amount (`0` through `Long.MAX_VALUE`).
     * @param datumOption Optional datum hash or inline datum.
     * @param scriptRef Optional Tag 24 reference script payload preserved in [KeepRaw].
     * @param multiAsset Optional multi-asset CBOR map for native tokens (derived from `typedMultiAsset` when `null`).
     * @param typedMultiAsset Optional typed [CardanoMultiAsset] model.
     * @param rawFields Integer-keyed map entries from a post-Alonzo map output.
     * @throws CborException If `lovelace < 0`.
     */
    @Throws(CborException::class)
    public constructor(
        address: ByteArray,
        lovelace: Long,
        datumOption: DatumOption?,
        scriptRef: KeepRaw<CborDataItem>?,
        multiAsset: CborMap?,
        typedMultiAsset: CardanoMultiAsset?,
        rawFields: Map<Long, CborDataItem>,
    ) : this(
        addressBytes = address.copyOf(),
        lovelace = nonNegativeLongToBigInt(lovelace, "CardanoTxOutput.lovelace"),
        datumOption = datumOption,
        scriptRef = scriptRef,
        multiAsset = multiAsset ?: typedMultiAsset?.toCborMap(),
        typedMultiAsset = typedMultiAsset,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [lovelace] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getLovelaceU64")
    public val lovelaceU64: ULong
        get() = lovelace.toLong().toULong()

    /**
     * Returns [lovelace] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit lovelace amount in `0..Long.MAX_VALUE`.
     * @throws CborException If [lovelace] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun lovelaceExactLong(): Long = uint64ExactLong(lovelace, "CardanoTxOutput.lovelace")

    /**
     * Alias for [lovelaceExactLong] returning [lovelace] as a signed `Long` when it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit lovelace amount in `0..Long.MAX_VALUE`.
     * @throws CborException If [lovelace] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun exactLong(): Long = lovelaceExactLong()

    /**
     * Returns a defensive copy of the raw output address bytes.
     *
     * @return Fresh copy of the address bytes.
     */
    public fun address(): ByteArray = addressBytes.copyOf()

    /**
     * Compares this transaction output to [other] by `address` bytes, [lovelace], [datumOption], [scriptRef],
     * [multiAsset], and `rawFields`.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoTxOutput] with equal fields and address bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxOutput) return false
        return lovelace == other.lovelace &&
            addressBytes.contentEquals(other.addressBytes) &&
            datumOption == other.datumOption &&
            scriptRef == other.scriptRef &&
            multiAsset == other.multiAsset &&
            typedMultiAsset == other.typedMultiAsset &&
            rawFields == other.rawFields
    }

    /**
     * Computes a hash code consistent with [equals] over all [CardanoTxOutput] fields and address bytes.
     *
     * @return Hash code for this [CardanoTxOutput].
     */
    override fun hashCode(): Int {
        var result = addressBytes.contentHashCode()
        result = 31 * result + lovelace.hashCode()
        result = 31 * result + (datumOption?.hashCode() ?: 0)
        result = 31 * result + (scriptRef?.hashCode() ?: 0)
        result = 31 * result + (multiAsset?.hashCode() ?: 0)
        result = 31 * result + (typedMultiAsset?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

    /**
     * Returns a string summary containing the lowercase hex address, [lovelace], and whether [multiAsset] is present.
     *
     * @return Human-readable summary of this [CardanoTxOutput].
     */
    override fun toString(): String =
        "CardanoTxOutput(address=${addressBytes.toHexString()}, lovelace=$lovelace, hasMultiAsset=${multiAsset != null})"

    /** Factory and decoding helpers for [CardanoTxOutput]. */
    public companion object {
        /**
         * Kotlin-only (`@JvmSynthetic`) factory creating a [CardanoTxOutput] with an unsigned 64-bit [lovelace] amount.
         *
         * @param address Raw Cardano address bytes (defensively copied).
         * @param lovelace Unsigned 64-bit lovelace coin amount (`0..2^64 - 1`).
         * @param datumOption Optional datum hash or inline datum.
         * @param scriptRef Optional Tag 24 reference script payload preserved in [KeepRaw].
         * @param multiAsset Optional multi-asset CBOR map for native tokens.
         * @param rawFields Integer-keyed map entries from a post-Alonzo map output (defaults to empty).
         * @return Newly constructed [CardanoTxOutput].
         */
        @JvmSynthetic
        public operator fun invoke(
            address: ByteArray,
            lovelace: ULong,
            datumOption: DatumOption? = null,
            scriptRef: KeepRaw<CborDataItem>? = null,
            multiAsset: CborMap? = null,
            rawFields: Map<Long, CborDataItem> = emptyMap(),
        ): CardanoTxOutput =
            CardanoTxOutput(
                address = address,
                lovelace = ulongToBigInteger(lovelace),
                datumOption = datumOption,
                scriptRef = scriptRef,
                multiAsset = multiAsset,
                rawFields = rawFields,
            )

        @JvmSynthetic
        internal fun trusted(
            address: ByteArray,
            lovelace: BigInteger,
            datumOption: DatumOption?,
            scriptRef: KeepRaw<CborDataItem>?,
            multiAsset: CborMap?,
            rawFields: Map<Long, CborDataItem>,
            typedMultiAsset: CardanoMultiAsset? = null,
        ): CardanoTxOutput =
            CardanoTxOutput(
                addressBytes = address,
                lovelace = lovelace,
                datumOption = datumOption,
                scriptRef = scriptRef,
                multiAsset = multiAsset,
                typedMultiAsset = typedMultiAsset,
                rawFields = rawFields,
                trustedMarker = true,
            )

        /**
         * Decodes a legacy array or post-Alonzo map transaction output [CborDataItem] under [era] rules.
         *
         * @param item Parsed CBOR array or map representing `transaction_output`.
         * @param era Target ledger era governing output format and embedded datum decoding.
         * @return Decoded [CardanoTxOutput].
         * @throws CborException If [item] does not conform to a valid transaction output for [era].
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra,
        ): CardanoTxOutput = CardanoStreamDecoders.decodeTxOutputFromItemDetached(item, era, era.readerDecoderConfig)
    }
}

/**
 * Era-aware Shelley through Dijkstra transaction body (`transaction_body` CDDL map) and Byron transaction helper.
 *
 * All integer-keyed entries from the wire `transaction_body` map (including unmodeled CDDL fields such as
 * certificates `4`, withdrawals `5`, updates `6`, auxiliary data hash `7`, mint `9`, network ID `15`,
 * collateral return `16`, total collateral `17`, voting procedures `19`, and proposal procedures `20`)
 * are preserved in `rawFields`.
 *
 * @property era Cardano ledger era under which this transaction body was decoded or constructed.
 * @property inputs Set of transaction inputs spent by this transaction (key `0`).
 * @property outputs Ordered list of transaction outputs produced by this transaction (key `1`).
 * @property fee Validated unsigned 64-bit transaction fee in lovelace (key `2`; `BigInteger.ZERO` for Byron transactions; see [feeExactLong] and [feeU64]).
 * @property ttl Optional upper validity slot bound (key `3`; use [ttlU64] or [ttlValue] for unsigned 64-bit access).
 * @property validityIntervalStart Optional lower validity slot bound (key `8`; use [validityIntervalStartU64] or [validityIntervalStartValue] for unsigned 64-bit access).
 * @property collateralInputs Optional set of collateral inputs for Plutus execution (key `13`).
 * @property requiredSigners Optional set of lowercase hex-encoded 28-byte required signer key hashes (key `14` in Alonzo through Conway, or legacy Dijkstra key-hash form).
 * @property referenceInputs Optional set of reference UTxO inputs (key `18`).
 * @property currentTreasuryValue Optional validated `0..2^64 - 1` current treasury value in lovelace (key `21`; see [currentTreasuryValueExactLong] and [currentTreasuryValueU64]).
 * @property treasuryDonation Optional validated `1..2^64 - 1` positive treasury donation in lovelace (key `22`; see [treasuryDonationExactLong] and [treasuryDonationU64]).
 * @property governanceThreshold Optional `update_committee` governance quorum [UnitInterval] extracted from `proposal[2][4]` under key `20`, when present.
 * @property mint Optional typed [CardanoMint] multi-asset mint/burn map decoded from key `9` (`Mary` through `Dijkstra`), or `null` when absent.
 * @property proposalProcedures Ordered list of typed [CardanoProposalProcedure] entries decoded from key `20` (`Conway` and `Dijkstra`; empty when absent).
 * @property guards Optional set of required guard credentials (Dijkstra key `14`).
 * @property subTransactions Optional set of wire-preserving [DijkstraSubTransaction] entries (Dijkstra key `23`).
 * @property requiredTopLevelGuards Optional map of required top-level guard credentials to optional [PlutusData] (Dijkstra key `24`).
 * @property directDeposits Optional map of lowercase hex reward accounts to lovelace deposit amounts (Dijkstra key `25`).
 * @property accountBalanceIntervals Optional map of lowercase hex reward accounts to ending [AccountBalanceInterval] constraints (Dijkstra key `26`).
 * @property startingAccountBalanceIntervals Optional map of lowercase hex reward accounts to starting [AccountBalanceInterval] constraints (Dijkstra key `27`).
 */
public class CardanoTxBody private constructor(
    public val era: CardanoEra,
    public val inputs: CborSet<CardanoTxInput>,
    public val outputs: List<CardanoTxOutput>,
    public val fee: BigInteger,
    public val ttl: Long?,
    public val validityIntervalStart: Long?,
    private val scriptDataHashBytes: ByteArray?,
    public val collateralInputs: CborSet<CardanoTxInput>?,
    public val requiredSigners: CborSet<String>?,
    public val referenceInputs: CborSet<CardanoTxInput>?,
    public val currentTreasuryValue: BigInteger?,
    public val treasuryDonation: BigInteger?,
    public val governanceThreshold: UnitInterval?,
    public val mint: CardanoMint?,
    public val proposalProcedures: List<CardanoProposalProcedure>,
    public val guards: CborSet<CardanoCredential>?,
    public val subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>?,
    public val requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
    public val directDeposits: Map<String, BigInteger>?,
    public val accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
    public val startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>?,
    /** Unmodifiable view of all integer-keyed CBOR entries present in the `transaction_body` map. */
    public val rawFields: Map<Long, CborDataItem>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a [CardanoTxBody] from validated `0..2^64 - 1` [BigInteger] coin amounts, defensively copying `scriptDataHash`
     * and wrapping `rawFields` in an unmodifiable map.
     *
     * @param era Cardano ledger era for this transaction body.
     * @param inputs Transaction inputs (key `0`).
     * @param outputs Transaction outputs (key `1`).
     * @param fee Explicit fee in lovelace (`0` through `2^64 - 1`; `BigInteger.ZERO` for Byron).
     * @param ttl Optional time-to-live slot (key `3`, raw 64-bit unsigned bits; see [ttlU64] and [ttlValue]).
     * @param validityIntervalStart Optional validity interval start slot (key `8`, raw 64-bit unsigned bits; see [validityIntervalStartU64] and [validityIntervalStartValue]).
     * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
     * @param collateralInputs Optional collateral input set (key `13`).
     * @param requiredSigners Optional required signer hex key-hash set (key `14`).
     * @param referenceInputs Optional reference input set (key `18`).
     * @param currentTreasuryValue Optional current treasury value in lovelace (`0` through `2^64 - 1`, key `21`).
     * @param treasuryDonation Optional strictly positive treasury donation in lovelace (`1` through `2^64 - 1`, key `22`).
     * @param governanceThreshold Optional governance proposal [UnitInterval] threshold.
     * @param guards Optional Dijkstra guard credential set (key `14`).
     * @param subTransactions Optional Dijkstra sub-transaction set (key `23`).
     * @param requiredTopLevelGuards Optional Dijkstra required top-level guards map (key `24`).
     * @param directDeposits Optional Dijkstra direct deposits map (`0` through `2^64 - 1` coin values, key `25`).
     * @param accountBalanceIntervals Optional Dijkstra ending account balance intervals map (key `26`).
     * @param startingAccountBalanceIntervals Optional Dijkstra starting account balance intervals map (key `27`).
     * @param rawFields Integer-keyed raw CBOR entries from the `transaction_body` map (defaults to empty).
     * @throws CborException If `fee`, `currentTreasuryValue`, `treasuryDonation`, or any `directDeposits` entry is out of valid coin bounds.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        era: CardanoEra,
        inputs: CborSet<CardanoTxInput>,
        outputs: List<CardanoTxOutput>,
        fee: BigInteger,
        ttl: Long? = null,
        validityIntervalStart: Long? = null,
        scriptDataHash: ByteArray? = null,
        collateralInputs: CborSet<CardanoTxInput>? = null,
        requiredSigners: CborSet<String>? = null,
        referenceInputs: CborSet<CardanoTxInput>? = null,
        currentTreasuryValue: BigInteger? = null,
        treasuryDonation: BigInteger? = null,
        governanceThreshold: UnitInterval? = null,
        guards: CborSet<CardanoCredential>? = null,
        subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null,
        requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
        directDeposits: Map<String, BigInteger>? = null,
        accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        era = era,
        inputs = inputs,
        outputs = outputs,
        fee = validateUint64BigInt(fee, "CardanoTxBody.fee"),
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHashBytes = scriptDataHash?.copyOf(),
        collateralInputs = collateralInputs,
        requiredSigners = requiredSigners,
        referenceInputs = referenceInputs,
        currentTreasuryValue = currentTreasuryValue?.let { validateUint64BigInt(it, "CardanoTxBody.currentTreasuryValue") },
        treasuryDonation = treasuryDonation?.let { validatePositiveCoinBigInt(it, "CardanoTxBody.treasuryDonation") },
        governanceThreshold = governanceThreshold,
        mint = null,
        proposalProcedures = emptyList(),
        guards = guards,
        subTransactions = subTransactions,
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = validateDirectDepositsMap(directDeposits, "CardanoTxBody.directDeposits"),
        accountBalanceIntervals = accountBalanceIntervals,
        startingAccountBalanceIntervals = startingAccountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /**
     * Creates a [CardanoTxBody] from non-negative `Long` coin amounts (`fee`, `currentTreasuryValue`) and positive `Long`
     * `treasuryDonation`, defensively copying `scriptDataHash` and wrapping `rawFields` in an unmodifiable map.
     *
     * @param era Cardano ledger era for this transaction body.
     * @param inputs Transaction inputs (key `0`).
     * @param outputs Transaction outputs (key `1`).
     * @param fee Non-negative explicit fee in lovelace (key `2`; `0L` for Byron).
     * @param ttl Optional time-to-live slot (key `3`).
     * @param validityIntervalStart Optional validity interval start slot (key `8`).
     * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
     * @param collateralInputs Optional collateral input set (key `13`).
     * @param requiredSigners Optional required signer hex key-hash set (key `14`).
     * @param referenceInputs Optional reference input set (key `18`).
     * @param currentTreasuryValue Optional non-negative current treasury value in lovelace (key `21`).
     * @param treasuryDonation Optional strictly positive treasury donation in lovelace (`> 0`, key `22`).
     * @param governanceThreshold Optional governance proposal [UnitInterval] threshold.
     * @param guards Optional Dijkstra guard credential set (key `14`).
     * @param subTransactions Optional Dijkstra sub-transaction set (key `23`).
     * @param requiredTopLevelGuards Optional Dijkstra required top-level guards map (key `24`).
     * @param directDeposits Optional Dijkstra direct deposits map (key `25`).
     * @param accountBalanceIntervals Optional Dijkstra ending account balance intervals map (key `26`).
     * @param startingAccountBalanceIntervals Optional Dijkstra starting account balance intervals map (key `27`).
     * @param rawFields Integer-keyed raw CBOR entries from the `transaction_body` map (defaults to empty).
     * @throws CborException If `fee < 0`, `currentTreasuryValue < 0`, `treasuryDonation <= 0`, or any `directDeposits` entry is out of bounds.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        era: CardanoEra,
        inputs: CborSet<CardanoTxInput>,
        outputs: List<CardanoTxOutput>,
        fee: Long,
        ttl: Long? = null,
        validityIntervalStart: Long? = null,
        scriptDataHash: ByteArray? = null,
        collateralInputs: CborSet<CardanoTxInput>? = null,
        requiredSigners: CborSet<String>? = null,
        referenceInputs: CborSet<CardanoTxInput>? = null,
        currentTreasuryValue: Long? = null,
        treasuryDonation: Long? = null,
        governanceThreshold: UnitInterval? = null,
        guards: CborSet<CardanoCredential>? = null,
        subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null,
        requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
        directDeposits: Map<String, BigInteger>? = null,
        accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        era = era,
        inputs = inputs,
        outputs = outputs,
        fee = nonNegativeLongToBigInt(fee, "CardanoTxBody.fee"),
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHash = scriptDataHash,
        collateralInputs = collateralInputs,
        requiredSigners = requiredSigners,
        referenceInputs = referenceInputs,
        currentTreasuryValue = currentTreasuryValue?.let { nonNegativeLongToBigInt(it, "CardanoTxBody.currentTreasuryValue") },
        treasuryDonation = treasuryDonation?.let { positiveLongToBigInt(it, "CardanoTxBody.treasuryDonation") },
        governanceThreshold = governanceThreshold,
        guards = guards,
        subTransactions = subTransactions,
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = directDeposits,
        accountBalanceIntervals = accountBalanceIntervals,
        startingAccountBalanceIntervals = startingAccountBalanceIntervals,
        rawFields = rawFields,
    )

    /**
     * Creates a [CardanoTxBody] including typed `mint` (key `9`) and `proposalProcedures` (key `20`) models.
     *
     * @param era Cardano ledger era for this transaction body.
     * @param inputs Transaction inputs (key `0`).
     * @param outputs Transaction outputs (key `1`).
     * @param fee Non-negative explicit fee in lovelace (key `2`; `0L` for Byron).
     * @param ttl Optional time-to-live slot (key `3`).
     * @param validityIntervalStart Optional validity interval start slot (key `8`).
     * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
     * @param collateralInputs Optional collateral input set (key `13`).
     * @param requiredSigners Optional required signer hex key-hash set (key `14`).
     * @param referenceInputs Optional reference input set (key `18`).
     * @param currentTreasuryValue Optional non-negative current treasury value in lovelace (key `21`).
     * @param treasuryDonation Optional strictly positive treasury donation in lovelace (`> 0`, key `22`).
     * @param governanceThreshold Optional governance proposal [UnitInterval] threshold (inferred from `proposalProcedures` if `null`).
     * @param mint Optional typed [CardanoMint] map (key `9`).
     * @param proposalProcedures Ordered list of typed [CardanoProposalProcedure] entries (key `20`).
     * @param guards Optional Dijkstra guard credential set (key `14`).
     * @param subTransactions Optional Dijkstra sub-transaction set (key `23`).
     * @param requiredTopLevelGuards Optional Dijkstra required top-level guards map (key `24`).
     * @param directDeposits Optional Dijkstra direct deposits map (key `25`).
     * @param accountBalanceIntervals Optional Dijkstra ending account balance intervals map (key `26`).
     * @param startingAccountBalanceIntervals Optional Dijkstra starting account balance intervals map (key `27`).
     * @param rawFields Integer-keyed raw CBOR entries from the `transaction_body` map.
     * @throws CborException If `fee < 0`, `currentTreasuryValue < 0`, `treasuryDonation <= 0`, or any `directDeposits` entry is out of bounds.
     */
    @Throws(CborException::class)
    public constructor(
        era: CardanoEra,
        inputs: CborSet<CardanoTxInput>,
        outputs: List<CardanoTxOutput>,
        fee: Long,
        ttl: Long?,
        validityIntervalStart: Long?,
        scriptDataHash: ByteArray?,
        collateralInputs: CborSet<CardanoTxInput>?,
        requiredSigners: CborSet<String>?,
        referenceInputs: CborSet<CardanoTxInput>?,
        currentTreasuryValue: Long?,
        treasuryDonation: Long?,
        governanceThreshold: UnitInterval?,
        mint: CardanoMint?,
        proposalProcedures: List<CardanoProposalProcedure>,
        guards: CborSet<CardanoCredential>?,
        subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>?,
        requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
        directDeposits: Map<String, BigInteger>?,
        accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
        startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>?,
        rawFields: Map<Long, CborDataItem>,
    ) : this(
        era = era,
        inputs = inputs,
        outputs = outputs,
        fee = nonNegativeLongToBigInt(fee, "CardanoTxBody.fee"),
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHashBytes = scriptDataHash?.copyOf(),
        collateralInputs = collateralInputs,
        requiredSigners = requiredSigners,
        referenceInputs = referenceInputs,
        currentTreasuryValue = currentTreasuryValue?.let { nonNegativeLongToBigInt(it, "CardanoTxBody.currentTreasuryValue") },
        treasuryDonation = treasuryDonation?.let { positiveLongToBigInt(it, "CardanoTxBody.treasuryDonation") },
        governanceThreshold = governanceThreshold ?: proposalProcedures.firstNotNullOfOrNull { it.committeeThreshold },
        mint = mint,
        proposalProcedures = if (proposalProcedures.isEmpty()) emptyList() else Collections.unmodifiableList(proposalProcedures.toList()),
        guards = guards,
        subTransactions = subTransactions,
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = validateDirectDepositsMap(directDeposits, "CardanoTxBody.directDeposits"),
        accountBalanceIntervals = accountBalanceIntervals,
        startingAccountBalanceIntervals = startingAccountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [fee] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getFeeU64")
    public val feeU64: ULong
        get() = fee.toLong().toULong()

    /** Unsigned 64-bit view of [ttl] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getTtlU64")
    public val ttlU64: ULong?
        get() = ttl?.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [ttl], or `null` when absent. */
    public val ttlValue: BigInteger?
        get() = ttlU64?.let(::ulongToBigInteger)

    /** Unsigned 64-bit view of [validityIntervalStart] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getValidityIntervalStartU64")
    public val validityIntervalStartU64: ULong?
        get() = validityIntervalStart?.toULong()

    /** Lossless unsigned `0..2^64 - 1` [BigInteger] view of [validityIntervalStart], or `null` when absent. */
    public val validityIntervalStartValue: BigInteger?
        get() = validityIntervalStartU64?.let(::ulongToBigInteger)

    /** Unsigned 64-bit view of [currentTreasuryValue] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getCurrentTreasuryValueU64")
    public val currentTreasuryValueU64: ULong?
        get() = currentTreasuryValue?.toLong()?.toULong()

    /** Unsigned 64-bit view of [treasuryDonation] spanning `1` through `2^64 - 1`. */
    @get:JvmName("getTreasuryDonationU64")
    public val treasuryDonationU64: ULong?
        get() = treasuryDonation?.toLong()?.toULong()

    /**
     * Returns [fee] as a signed `Long` if it fits in `0..Long.MAX_VALUE`.
     *
     * @return Signed 64-bit fee in `0..Long.MAX_VALUE`.
     * @throws CborException If [fee] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun feeExactLong(): Long = uint64ExactLong(fee, "CardanoTxBody.fee")

    /**
     * Returns [ttlValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`, or `null` when [ttl] is absent.
     *
     * @return Signed 64-bit TTL slot in `0..Long.MAX_VALUE`, or `null`.
     * @throws CborException If [ttlValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun ttlExactLong(): Long? = ttlValue?.let { uint64ExactLong(it, "CardanoTxBody.ttl") }

    /**
     * Returns [validityIntervalStartValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`, or `null` when absent.
     *
     * @return Signed 64-bit validity start slot in `0..Long.MAX_VALUE`, or `null`.
     * @throws CborException If [validityIntervalStartValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun validityIntervalStartExactLong(): Long? =
        validityIntervalStartValue?.let { uint64ExactLong(it, "CardanoTxBody.validityIntervalStart") }

    /**
     * Returns [currentTreasuryValue] as a signed `Long` if it fits in `0..Long.MAX_VALUE`, or `null` when absent.
     *
     * @return Signed 64-bit current treasury value in `0..Long.MAX_VALUE`, or `null`.
     * @throws CborException If [currentTreasuryValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun currentTreasuryValueExactLong(): Long? =
        currentTreasuryValue?.let { uint64ExactLong(it, "CardanoTxBody.currentTreasuryValue") }

    /**
     * Returns [treasuryDonation] as a signed `Long` if it fits in `1..Long.MAX_VALUE`, or `null` when absent.
     *
     * @return Signed 64-bit treasury donation in `1..Long.MAX_VALUE`, or `null`.
     * @throws CborException If [treasuryDonation] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun treasuryDonationExactLong(): Long? =
        treasuryDonation?.let { uint64ExactLong(it, "CardanoTxBody.treasuryDonation") }

    /**
     * Returns a defensive copy of the 32-byte `script_data_hash` (key `11`), or `null` when absent.
     *
     * @return Fresh copy of the script data hash bytes, or `null`.
     */
    public fun scriptDataHash(): ByteArray? = scriptDataHashBytes?.copyOf()

    /**
     * Compares this transaction body to [other] across all modeled fields, [scriptDataHash] bytes, and [rawFields].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoTxBody] with equal fields and script data hash bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxBody) return false
        val scriptHashMatches =
            when {
                scriptDataHashBytes == null && other.scriptDataHashBytes == null -> true
                scriptDataHashBytes != null && other.scriptDataHashBytes != null ->
                    scriptDataHashBytes.contentEquals(other.scriptDataHashBytes)
                else -> false
            }
        return era == other.era &&
            inputs == other.inputs &&
            outputs == other.outputs &&
            fee == other.fee &&
            ttl == other.ttl &&
            validityIntervalStart == other.validityIntervalStart &&
            scriptHashMatches &&
            collateralInputs == other.collateralInputs &&
            requiredSigners == other.requiredSigners &&
            referenceInputs == other.referenceInputs &&
            currentTreasuryValue == other.currentTreasuryValue &&
            treasuryDonation == other.treasuryDonation &&
            governanceThreshold == other.governanceThreshold &&
            mint == other.mint &&
            proposalProcedures == other.proposalProcedures &&
            guards == other.guards &&
            subTransactions == other.subTransactions &&
            requiredTopLevelGuards == other.requiredTopLevelGuards &&
            directDeposits == other.directDeposits &&
            accountBalanceIntervals == other.accountBalanceIntervals &&
            startingAccountBalanceIntervals == other.startingAccountBalanceIntervals &&
            rawFields == other.rawFields
    }

    /**
     * Computes a hash code consistent with [equals] over all [CardanoTxBody] fields, script data hash bytes, and [rawFields].
     *
     * @return Hash code for this [CardanoTxBody].
     */
    override fun hashCode(): Int {
        var result = era.hashCode()
        result = 31 * result + inputs.hashCode()
        result = 31 * result + outputs.hashCode()
        result = 31 * result + fee.hashCode()
        result = 31 * result + (ttl?.hashCode() ?: 0)
        result = 31 * result + (validityIntervalStart?.hashCode() ?: 0)
        result = 31 * result + (scriptDataHashBytes?.contentHashCode() ?: 0)
        result = 31 * result + (collateralInputs?.hashCode() ?: 0)
        result = 31 * result + (requiredSigners?.hashCode() ?: 0)
        result = 31 * result + (referenceInputs?.hashCode() ?: 0)
        result = 31 * result + (currentTreasuryValue?.hashCode() ?: 0)
        result = 31 * result + (treasuryDonation?.hashCode() ?: 0)
        result = 31 * result + (governanceThreshold?.hashCode() ?: 0)
        result = 31 * result + (mint?.hashCode() ?: 0)
        result = 31 * result + proposalProcedures.hashCode()
        result = 31 * result + (guards?.hashCode() ?: 0)
        result = 31 * result + (subTransactions?.hashCode() ?: 0)
        result = 31 * result + (requiredTopLevelGuards?.hashCode() ?: 0)
        result = 31 * result + (directDeposits?.hashCode() ?: 0)
        result = 31 * result + (accountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + (startingAccountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

    /** Factory and decoding helpers for [CardanoTxBody]. */
    public companion object {
        @get:JvmSynthetic
        internal val DIJKSTRA_ONLY_KEYS = setOf(23L, 24L, 25L, 26L, 27L)

        /**
         * Kotlin-only (`@JvmSynthetic`) factory creating a [CardanoTxBody] from unsigned 64-bit [ULong] coin and slot fields.
         *
         * @param era Cardano ledger era for this transaction body.
         * @param inputs Transaction inputs (key `0`).
         * @param outputs Transaction outputs (key `1`).
         * @param fee Unsigned 64-bit explicit fee in lovelace (key `2`).
         * @param ttl Optional unsigned 64-bit time-to-live slot (key `3`).
         * @param validityIntervalStart Optional unsigned 64-bit validity interval start slot (key `8`).
         * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
         * @param collateralInputs Optional collateral input set (key `13`).
         * @param requiredSigners Optional required signer hex key-hash set (key `14`).
         * @param referenceInputs Optional reference input set (key `18`).
         * @param currentTreasuryValue Optional unsigned 64-bit current treasury value in lovelace (key `21`).
         * @param treasuryDonation Optional strictly positive unsigned 64-bit treasury donation in lovelace (`> 0u`, key `22`).
         * @param governanceThreshold Optional governance proposal [UnitInterval] threshold.
         * @param guards Optional Dijkstra guard credential set (key `14`).
         * @param subTransactions Optional Dijkstra sub-transaction set (key `23`).
         * @param requiredTopLevelGuards Optional Dijkstra required top-level guards map (key `24`).
         * @param directDeposits Optional Dijkstra direct deposits map (key `25`).
         * @param accountBalanceIntervals Optional Dijkstra ending account balance intervals map (key `26`).
         * @param startingAccountBalanceIntervals Optional Dijkstra starting account balance intervals map (key `27`).
         * @param rawFields Integer-keyed raw CBOR entries from the `transaction_body` map (defaults to empty).
         * @return Newly constructed [CardanoTxBody].
         * @throws CborException If `treasuryDonation == 0uL` or any [directDeposits] value is out of bounds.
         */
        @JvmSynthetic
        @Throws(CborException::class)
        public operator fun invoke(
            era: CardanoEra,
            inputs: CborSet<CardanoTxInput>,
            outputs: List<CardanoTxOutput>,
            fee: ULong,
            ttl: ULong? = null,
            validityIntervalStart: ULong? = null,
            scriptDataHash: ByteArray? = null,
            collateralInputs: CborSet<CardanoTxInput>? = null,
            requiredSigners: CborSet<String>? = null,
            referenceInputs: CborSet<CardanoTxInput>? = null,
            currentTreasuryValue: ULong? = null,
            treasuryDonation: ULong? = null,
            governanceThreshold: UnitInterval? = null,
            guards: CborSet<CardanoCredential>? = null,
            subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null,
            requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
            directDeposits: Map<String, BigInteger>? = null,
            accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
            startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
            rawFields: Map<Long, CborDataItem> = emptyMap(),
        ): CardanoTxBody =
            CardanoTxBody(
                era = era,
                inputs = inputs,
                outputs = outputs,
                fee = ulongToBigInteger(fee),
                ttl = ttl?.toLong(),
                validityIntervalStart = validityIntervalStart?.toLong(),
                scriptDataHash = scriptDataHash,
                collateralInputs = collateralInputs,
                requiredSigners = requiredSigners,
                referenceInputs = referenceInputs,
                currentTreasuryValue = currentTreasuryValue?.let(::ulongToBigInteger),
                treasuryDonation = treasuryDonation?.let { validatePositiveCoinBigInt(ulongToBigInteger(it), "CardanoTxBody.treasuryDonation") },
                governanceThreshold = governanceThreshold,
                guards = guards,
                subTransactions = subTransactions,
                requiredTopLevelGuards = requiredTopLevelGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = accountBalanceIntervals,
                startingAccountBalanceIntervals = startingAccountBalanceIntervals,
                rawFields = rawFields,
            )

        @JvmSynthetic
        internal fun trusted(
            era: CardanoEra,
            inputs: CborSet<CardanoTxInput>,
            outputs: List<CardanoTxOutput>,
            fee: BigInteger,
            ttl: Long? = null,
            validityIntervalStart: Long? = null,
            scriptDataHash: ByteArray? = null,
            collateralInputs: CborSet<CardanoTxInput>? = null,
            requiredSigners: CborSet<String>? = null,
            referenceInputs: CborSet<CardanoTxInput>? = null,
            currentTreasuryValue: BigInteger? = null,
            treasuryDonation: BigInteger? = null,
            governanceThreshold: UnitInterval? = null,
            guards: CborSet<CardanoCredential>? = null,
            subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null,
            requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
            directDeposits: Map<String, BigInteger>? = null,
            accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
            startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
            rawFields: Map<Long, CborDataItem> = emptyMap(),
            mint: CardanoMint? = null,
            proposalProcedures: List<CardanoProposalProcedure> = emptyList(),
        ): CardanoTxBody =
            CardanoTxBody(
                era = era,
                inputs = inputs,
                outputs = outputs,
                fee = fee,
                ttl = ttl,
                validityIntervalStart = validityIntervalStart,
                scriptDataHashBytes = scriptDataHash,
                collateralInputs = collateralInputs,
                requiredSigners = requiredSigners,
                referenceInputs = referenceInputs,
                currentTreasuryValue = currentTreasuryValue,
                treasuryDonation = treasuryDonation,
                governanceThreshold = governanceThreshold,
                mint = mint,
                proposalProcedures = proposalProcedures,
                guards = guards,
                subTransactions = subTransactions,
                requiredTopLevelGuards = requiredTopLevelGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = accountBalanceIntervals,
                startingAccountBalanceIntervals = startingAccountBalanceIntervals,
                rawFields = rawFields,
                trustedMarker = true,
            )

        /**
         * Decodes a Shelley through Dijkstra map-based transaction body or Byron `[inputs, outputs, attributes]`
         * transaction body while retaining the exact wire slice in [KeepRaw] so callers can compute external
         * transaction IDs.
         *
         * @param bytes Complete CBOR-encoded transaction body bytes.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [bytes] is malformed, has trailing data, or violates [era] body constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                bytes = bytes,
                config = era.readerDecoderConfig,
                era = era,
                maxMessageBytes = era.readerDecoderConfig.streamConstraints.maxDocumentBytes,
            )

        /**
         * Decodes a complete transaction body from [bytes] under explicit [config], [era], and [maxMessageBytes],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded transaction body bytes.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates [era] body constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> = CardanoStreamDecoders.decodeTxBodyKeepRaw(bytes, config, era, maxMessageBytes)

        /**
         * Decodes a complete transaction body from [bytes] under [era] semantic rules and custom [config],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded transaction body bytes.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [bytes] is malformed, has trailing data, or violates [era] body constraints.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                bytes = bytes,
                config = config,
                era = era,
                maxMessageBytes = config.streamConstraints.maxDocumentBytes,
            )

        /**
         * Decodes a complete transaction body from [buffer] under [era] rules, advancing the buffer position
         * to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded transaction body.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [buffer] is malformed, has trailing data, or violates [era] body constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                buffer = buffer,
                config = era.readerDecoderConfig,
                era = era,
                maxMessageBytes = era.readerDecoderConfig.streamConstraints.maxDocumentBytes,
            )

        /**
         * Decodes a complete transaction body from [buffer] under explicit [config], [era], and [maxMessageBytes],
         * advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded transaction body.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates [era] body constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> = CardanoStreamDecoders.decodeTxBodyKeepRaw(buffer, config, era, maxMessageBytes)

        /**
         * Decodes a complete transaction body from [buffer] under [era] semantic rules and custom [config],
         * advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded transaction body.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If [buffer] is malformed, has trailing data, or violates [era] body constraints.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                buffer = buffer,
                config = config,
                era = era,
                maxMessageBytes = config.streamConstraints.maxDocumentBytes,
            )

        /**
         * Decodes the first transaction body from [bytes] under [era] rules while ignoring trailing bytes,
         * retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded transaction body.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body is malformed or violates [era] constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                bytes = bytes,
                config = era.readerDecoderConfig,
                era = era,
                maxMessageBytes = era.readerDecoderConfig.streamConstraints.maxDocumentBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first transaction body from [bytes] under explicit [config], [era], and [maxMessageBytes],
         * ignoring trailing bytes and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded transaction body.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body exceeds [maxMessageBytes], is malformed,
         * or violates [era] constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                bytes = bytes,
                config = config,
                era = era,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first transaction body from [bytes] under [era] semantic rules and custom [config],
         * ignoring trailing bytes and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded transaction body.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body is malformed or violates [era] constraints.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                bytes = bytes,
                config = config,
                era = era,
                maxMessageBytes = config.streamConstraints.maxDocumentBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first transaction body from [buffer] under [era] rules, advancing the buffer position
         * past the consumed body while leaving trailing bytes unread and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer starting with an encoded transaction body.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body is malformed or violates [era] constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                buffer = buffer,
                config = era.readerDecoderConfig,
                era = era,
                maxMessageBytes = era.readerDecoderConfig.streamConstraints.maxDocumentBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first transaction body from [buffer] under explicit [config], [era], and [maxMessageBytes],
         * advancing the buffer position past the consumed body and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer starting with an encoded transaction body.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body exceeds [maxMessageBytes], is malformed,
         * or violates [era] constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                buffer = buffer,
                config = config,
                era = era,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first transaction body from [buffer] under [era] semantic rules and custom [config],
         * advancing the buffer position past the consumed body and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer starting with an encoded transaction body.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding the era's default decoder settings.
         * @return Decoded [CardanoTxBody] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction body is malformed or violates [era] constraints.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): KeepRaw<CardanoTxBody> =
            CardanoStreamDecoders.decodeTxBodyKeepRaw(
                buffer = buffer,
                config = config,
                era = era,
                maxMessageBytes = config.streamConstraints.maxDocumentBytes,
                requireFullInput = false,
            )

        /**
         * Decodes a transaction body [CborDataItem] under [era] rules.
         *
         * For [CardanoEra.BYRON], decodes the 3-element Byron array `[inputs, outputs, attributes]` and
         * sets [CardanoTxBody.fee] to `0L` with an empty [CardanoTxBody.rawFields] map (Byron transaction fees are implicit UTxO differences).
         * For Shelley through Dijkstra, decodes the integer-keyed `transaction_body` CBOR map and rejects
         * Dijkstra-only keys (`23` through `27`) in pre-Dijkstra eras.
         *
         * @param item Parsed CBOR map (Shelley through Dijkstra) or 3-element CBOR array (Byron).
         * @param era Target ledger era rules (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoTxBody].
         * @throws CborException If [item] is missing required keys, contains era-disallowed keys, or has invalid field encodings.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoTxBody {
            if (era == CardanoEra.BYRON) {
                val arr = requireArray(item, "ByronTxBody", minSize = 3, maxSize = 3)
                val rawIn = requireArray(arr[0], "ByronTxBody.inputs")
                if (rawIn.isEmpty()) throw CborException("Byron transaction inputs must not be empty")
                val inputs =
                    CborSet.of(
                        rawIn.map { inEntry ->
                            val pair = requireArray(inEntry, "ByronTxIn", minSize = 2, maxSize = 2, allowedTag = 0uL)
                            val inType = requireUint(pair[0], "ByronTxIn.type")
                            if (inType != 0L) {
                                throw CborException("Unsupported ByronTxIn type $inType (expected 0)")
                            }
                            val ptr = KeepRaw.decodeEmbeddedTag24(pair[1], CardanoEra.BYRON) { CardanoTxInput.fromDataItem(it) }
                            ptr.value
                        },
                        nonEmpty = true,
                        rejectDuplicates = false,
                    )
                val rawOut = requireArray(arr[1], "ByronTxBody.outputs")
                if (rawOut.isEmpty()) throw CborException("Byron transaction outputs must not be empty")
                val outputs =
                    rawOut.map { outEntry ->
                        val outArr = requireArray(outEntry, "ByronTxOut", minSize = 2, maxSize = 2)
                        requireArray(outArr[0], "ByronTxOut.address", minSize = 2, maxSize = 2)
                        val addrBytes = Cbor.rawBytesOrNull(outArr[0]) ?: Cbor.encodeToByteArray(outArr[0])
                        CardanoLedgerValidation.validateCardanoAddress(addrBytes, "ByronTxOut.address")
                        val coin = requireCoinBigInt(outArr[1], "ByronTxOut.coin")
                        CardanoTxOutput.trusted(addrBytes, coin, null, null, null, emptyMap())
                    }
                val attrMap = requireMap(arr[2], "ByronTxBody.attributes")
                CardanoLedgerValidation.enforceAstDuplicateKeysRecursively(
                    attrMap,
                    CardanoEra.BYRON.decoderConfig.duplicateMapKeyPolicy,
                    "ByronTxBody.attributes",
                )
                return trusted(era = CardanoEra.BYRON, inputs = inputs, outputs = outputs, fee = BigInteger.ZERO)
            }

            val map = requireMap(item, "$era transaction_body")
            val dupPolicy = era.decoderConfig.duplicateMapKeyPolicy
            requireNoDuplicateMapEntriesForEra(map, era, "transaction_body")
            for ((keyItem, valItem) in map.entryPairs) {
                if (keyItem.tag != null) {
                    throw CborException("Unexpected CBOR tag ${keyItem.tag} on $era transaction_body key")
                }
                if (dupPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT) {
                    requireNoDuplicateMapKeysDeepForEra(keyItem, era, "transaction_body.key")
                }
                CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                    keyItem,
                    "$era transaction_body.key",
                    allowSetTag258 = era.allowSetTag258,
                )
                val isKnownPositiveKey =
                    keyItem is CborInteger &&
                        keyItem.majorType == CborMajorType.POSITIVE_INTEGER &&
                        keyItem.ulongValue <= 27uL
                val isPlutusSubtree =
                    isKnownPositiveKey &&
                        (keyItem.ulongValue == 23uL || keyItem.ulongValue == 24uL)
                val isPlutusBearingField =
                    isKnownPositiveKey &&
                        (keyItem.ulongValue == 1uL || keyItem.ulongValue == 23uL || keyItem.ulongValue == 24uL)
                if (!isPlutusBearingField && dupPolicy == technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT) {
                    requireNoDuplicateMapKeysDeepForEra(valItem, era, "transaction_body[$keyItem]")
                }
                if (!isPlutusSubtree && isKnownPositiveKey) {
                    CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                        valItem,
                        "$era transaction_body",
                        allowSetTag258 = era.allowSetTag258,
                    )
                }
            }
            if (era < CardanoEra.DIJKSTRA) {
                for (dijkstraKey in DIJKSTRA_ONLY_KEYS) {
                    if (map.containsKey(CborInteger(dijkstraKey))) {
                        throw CborException("transaction_body key $dijkstraKey requires DIJKSTRA era, got $era")
                    }
                }
            }
            val inputsItem = map[CborInteger(0)] ?: throw CborException("$era transaction_body missing required key 0 (inputs)")
            val outputsItem = map[CborInteger(1)] ?: throw CborException("$era transaction_body missing required key 1 (outputs)")
            val feeItem = map[CborInteger(2)] ?: throw CborException("$era transaction_body missing required key 2 (fee)")

            // In Conway inputs is enforced non-empty; in Dijkstra `0 : set<transaction_input>` may be empty when sub_transactions supply inputs.
            val nonEmptyInputs = era == CardanoEra.CONWAY
            val enforceNonEmptySets = era >= CardanoEra.CONWAY
            val inputs = CborSet.fromDataItem(inputsItem, era, nonEmpty = nonEmptyInputs) { CardanoTxInput.fromDataItem(it) }
            val outputsArr = requireArray(outputsItem, "$era transaction_body.outputs")
            val outputs = outputsArr.map { CardanoTxOutput.fromDataItem(it, era) }
            val fee = requireCoinBigInt(feeItem, "$era transaction_body.fee")
            val ttl = map[CborInteger(3)]?.let { requireUint(it, "transaction_body.ttl") }
            map[CborInteger(5)]?.let {
                CardanoLedgerValidation.validateWithdrawalsFromItem(it, dupPolicy, "transaction_body.withdrawals")
            }
            val validityStart = map[CborInteger(8)]?.let { requireUint(it, "transaction_body.validity_interval_start") }
            val mint =
                map[CborInteger(9)]?.let {
                    if (era < CardanoEra.MARY) {
                        throw CborException("transaction_body key 9 (mint) requires MARY or later era, got $era")
                    }
                    CardanoMint.fromDataItem(it, era)
                }
            val scriptDataHash = map[CborInteger(11)]?.let { requireBytes(it, "transaction_body.script_data_hash", 32) }
            val collateral =
                map[CborInteger(13)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = enforceNonEmptySets) { elem -> CardanoTxInput.fromDataItem(elem) }
                }

            val (guards, signers) =
                map[CborInteger(14)]?.let { rawField14 ->
                    CardanoStreamDecoders.decodeField14SignersOrGuards(rawField14, era)
                } ?: (null to null)

            map[CborInteger(16)]?.let {
                if (era < CardanoEra.BABBAGE) {
                    throw CborException("transaction_body key 16 (collateral_return) requires BABBAGE or later era, got $era")
                }
                CardanoTxOutput.fromDataItem(it, era)
            }
            val refInputs =
                map[CborInteger(18)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = enforceNonEmptySets) { elem -> CardanoTxInput.fromDataItem(elem) }
                }
            map[CborInteger(19)]?.let {
                if (era < CardanoEra.CONWAY) {
                    throw CborException("transaction_body key 19 (voting_procedures) requires CONWAY or later era, got $era")
                }
                CardanoLedgerValidation.validateVotingProceduresFromItem(it, dupPolicy, "transaction_body.voting_procedures")
            }
            val proposalProcedures =
                map[CborInteger(20)]?.let {
                    if (era < CardanoEra.CONWAY) {
                        throw CborException("transaction_body key 20 (proposal_procedures) requires CONWAY or later era, got $era")
                    }
                    CardanoLedgerValidation.decodeProposalProceduresListFromItem(it, era, "transaction_body.proposal_procedures")
                } ?: emptyList()
            val govThreshold = proposalProcedures.firstNotNullOfOrNull { it.committeeThreshold }
            val currentTreasury = map[CborInteger(21)]?.let { requireCoinBigInt(it, "transaction_body.current_treasury_value") }
            val treasuryDonation =
                map[CborInteger(22)]?.let {
                    requirePositiveCoinBigInt(it, "transaction_body.treasury_donation")
                }

            val subTransactions =
                map[CborInteger(23)]?.let { rawSubs ->
                    CborSet.fromDataItem(rawSubs, era, nonEmpty = true) { subElem ->
                        KeepRaw.fromDataItem(subElem, era) { DijkstraSubTransaction.fromDataItem(it) }
                    }
                }
            val reqTopLevelGuards = map[CborInteger(24)]?.let { decodeRequiredTopLevelGuards(it, era) }
            val directDeposits = map[CborInteger(25)]?.let { decodeDirectDeposits(it) }
            val accountIntervals =
                map[CborInteger(26)]?.let { decodeAccountBalanceIntervals(it, "transaction_body.account_balance_intervals") }
            val startingAccountIntervals =
                map[CborInteger(27)]?.let { decodeAccountBalanceIntervals(it, "transaction_body.starting_account_balance_intervals") }

            return trusted(
                era = era,
                inputs = inputs,
                outputs = outputs,
                fee = fee,
                ttl = ttl,
                validityIntervalStart = validityStart,
                scriptDataHash = scriptDataHash,
                collateralInputs = collateral,
                requiredSigners = signers,
                referenceInputs = refInputs,
                currentTreasuryValue = currentTreasury,
                treasuryDonation = treasuryDonation,
                governanceThreshold = govThreshold,
                guards = guards,
                subTransactions = subTransactions,
                requiredTopLevelGuards = reqTopLevelGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = accountIntervals,
                startingAccountBalanceIntervals = startingAccountIntervals,
                rawFields = extractRawFields(map, era, plutusBodyFields = era >= CardanoEra.DIJKSTRA),
                mint = mint,
                proposalProcedures = proposalProcedures,
            )
        }
    }
}

/**
 * Decoded read-only Cardano transaction spanning Shelley through Dijkstra eras.
 *
 * Retains exact [KeepRaw] wire slices for [body] and [auxiliaryData] so callers can compute external
 * transaction IDs or auxiliary data digests without built-in cryptographic hashing.
 *
 * @constructor Creates a decoded Cardano transaction.
 * @property era Cardano ledger era for this transaction.
 * @property body Decoded transaction body wrapped in [KeepRaw] to preserve its exact wire bytes.
 * @property witnessSet Decoded transaction witness set.
 * @property auxiliaryData Optional auxiliary data wrapped in [KeepRaw] to preserve its exact wire bytes, or `null` when absent.
 * @property isValid Phase-2 script validation flag (`true` for Shelley through Mary and mempool transactions).
 */
public class CardanoTransaction
    @JvmOverloads
    constructor(
        public val era: CardanoEra,
        public val body: KeepRaw<CardanoTxBody>,
        public val witnessSet: CardanoWitnessSet,
        public val auxiliaryData: KeepRaw<CardanoAuxiliaryData>? = null,
        public val isValid: Boolean = true,
    ) {
        /**
         * Compares this transaction to [other] by [era], [body], [witnessSet], [auxiliaryData], and [isValid].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CardanoTransaction] with equal fields, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is CardanoTransaction &&
                        era == other.era &&
                        body == other.body &&
                        witnessSet == other.witnessSet &&
                        auxiliaryData == other.auxiliaryData &&
                        isValid == other.isValid
                )

        /**
         * Computes a hash code consistent with [equals] from [era], [body], [witnessSet], [auxiliaryData], and [isValid].
         *
         * @return Hash code for this [CardanoTransaction].
         */
        override fun hashCode(): Int {
            var result = era.hashCode()
            result = 31 * result + body.hashCode()
            result = 31 * result + witnessSet.hashCode()
            result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
            result = 31 * result + isValid.hashCode()
            return result
        }

        /**
         * Returns a summary string containing [era], input and output counts from [body], and [isValid].
         *
         * @return Human-readable summary of this [CardanoTransaction].
         */
        override fun toString(): String =
            "CardanoTransaction(era=$era, inputs=${body.value.inputs.size}, outputs=${body.value.outputs.size}, isValid=$isValid)"

        /** Factory and decoding delegates forwarding to [CardanoTransactionReader]. */
        public companion object {
            /**
             * Decodes a complete standalone transaction (or HFC `[hfc_tag, tx]` envelope) from [bytes],
             * auto-detecting the era and retaining the exact wire slice in [KeepRaw].
             *
             * @param bytes Complete CBOR-encoded transaction bytes.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [bytes] is malformed, has trailing data, or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(bytes: ByteArray): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes)

            /**
             * Decodes a complete standalone transaction (or HFC `[hfc_tag, tx]` envelope) from [bytes]
             * using explicit [config], auto-detecting the era and retaining the exact wire slice in [KeepRaw].
             *
             * @param bytes Complete CBOR-encoded transaction bytes.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [bytes] is malformed, has trailing data, or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, config)

            /**
             * Decodes a complete standalone transaction (or matching HFC `[hfc_tag, tx]` envelope) from [bytes]
             * under [era] rules, retaining the exact wire slice in [KeepRaw].
             *
             * @param bytes Complete CBOR-encoded transaction bytes.
             * @param era Target Shelley through Dijkstra ledger era.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, era)

            /**
             * Decodes a complete standalone transaction (or matching HFC `[hfc_tag, tx]` envelope) from [bytes]
             * under [era] rules and custom [config], retaining the exact wire slice in [KeepRaw].
             *
             * @param bytes Complete CBOR-encoded transaction bytes.
             * @param era Target Shelley through Dijkstra ledger era.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, era, config)

            /**
             * Decodes a complete standalone transaction (or HFC `[hfc_tag, tx]` envelope) from [buffer],
             * advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [buffer] is malformed, has trailing data, or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer)

            /**
             * Decodes a complete standalone transaction (or HFC `[hfc_tag, tx]` envelope) from [buffer]
             * using explicit [config], advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [buffer] is malformed, has trailing data, or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, config)

            /**
             * Decodes a complete standalone transaction (or matching HFC `[hfc_tag, tx]` envelope) from [buffer]
             * under [era] rules, advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, era)

            /**
             * Decodes a complete standalone transaction (or matching HFC `[hfc_tag, tx]` envelope) from [buffer]
             * under [era] rules and custom [config], advancing the buffer position to its limit.
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, era, config)

            /**
             * Decodes the first transaction (or HFC `[hfc_tag, tx]` envelope) from [bytes], ignoring any trailing
             * bytes and auto-detecting the era.
             *
             * @param bytes CBOR bytes starting with an encoded transaction.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(bytes: ByteArray): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes)

            /**
             * Decodes the first transaction (or HFC `[hfc_tag, tx]` envelope) from [bytes] under explicit [config],
             * ignoring any trailing bytes and auto-detecting the era.
             *
             * @param bytes CBOR bytes starting with an encoded transaction.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, config)

            /**
             * Decodes the first transaction (or matching HFC `[hfc_tag, tx]` envelope) from [bytes] under [era] rules,
             * ignoring any trailing bytes.
             *
             * @param bytes CBOR bytes starting with an encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, era)

            /**
             * Decodes the first transaction (or matching HFC `[hfc_tag, tx]` envelope) from [bytes] under [era] rules
             * and custom [config], ignoring any trailing bytes.
             *
             * @param bytes CBOR bytes starting with an encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, era, config)

            /**
             * Decodes the first transaction (or HFC `[hfc_tag, tx]` envelope) from [buffer], advancing the buffer
             * position past the consumed transaction while leaving trailing bytes unread.
             *
             * @param buffer Readable buffer starting with an encoded transaction.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer)

            /**
             * Decodes the first transaction (or HFC `[hfc_tag, tx]` envelope) from [buffer] under explicit [config],
             * advancing the buffer position past the consumed transaction while leaving trailing bytes unread.
             *
             * @param buffer Readable buffer starting with an encoded transaction.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, config)

            /**
             * Decodes the first transaction (or matching HFC `[hfc_tag, tx]` envelope) from [buffer] under [era] rules,
             * advancing the buffer position past the consumed transaction while leaving trailing bytes unread.
             *
             * @param buffer Readable buffer starting with an encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, era)

            /**
             * Decodes the first transaction (or matching HFC `[hfc_tag, tx]` envelope) from [buffer] under [era] rules
             * and custom [config], advancing the buffer position past the consumed transaction.
             *
             * @param buffer Readable buffer starting with an encoded transaction.
             * @param era Target Shelley through Dijkstra ledger era.
             * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
             * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
             * or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, era, config)

            /**
             * Decodes a standalone transaction [CborDataItem] (or HFC `[hfc_tag, tx]` envelope), auto-detecting the era.
             *
             * @param item Parsed CBOR transaction tuple or HFC wrapper.
             * @return Decoded [CardanoTransaction].
             * @throws CborException If [item] is malformed or represents an unsupported Byron transaction.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): CardanoTransaction = CardanoTransactionReader.fromDataItem(item)

            /**
             * Decodes a standalone transaction [CborDataItem] (or matching HFC `[hfc_tag, tx]` envelope) under [era] rules.
             *
             * @param item Parsed CBOR transaction tuple or HFC wrapper.
             * @param era Target Shelley through Dijkstra ledger era.
             * @return Decoded [CardanoTransaction].
             * @throws CborException If [era] is [CardanoEra.BYRON], or if [item] is malformed or violates [era] rules.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra,
            ): CardanoTransaction = CardanoTransactionReader.fromDataItem(item, era)
        }
    }

/**
 * Read-only multi-era Cardano transaction and block-transaction reader spanning Shelley through Dijkstra eras.
 *
 * Supported wire layouts include:
 * - Shelley through Mary 3-element transactions `[transaction_body, transaction_witness_set, auxiliary_data / nil]`.
 * - Alonzo through Conway 4-element transactions `[transaction_body, transaction_witness_set, is_valid : bool, auxiliary_data / nil]`
 *   and 3-element transactions `[transaction_body, transaction_witness_set, auxiliary_data / nil]`.
 * - Dijkstra 4-element `block_transaction` (`[transaction_body, transaction_witness_set, auxiliary_data / nil, is_valid : bool]`)
 *   and 3- or 4-element `mempool_transaction` (`[body, wits, aux/nil]` or `[body, wits, true, aux/nil]`).
 * - HardForkCombinator `[hfc_tag, tx]` and `[hfc_tag, block]` envelopes (`hfc_tag` in `2` through `8` via [CardanoEra.fromHfcBlockTag]).
 *
 * Retains exact [KeepRaw] wire slices on [CardanoTransaction.body] and [CardanoTransaction.auxiliaryData] so callers
 * can compute external digests (such as `Blake2b-256` transaction IDs) outside `kotlinx-cbor`.
 */
public object CardanoTransactionReader {
    /**
     * Decodes a complete standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes],
     * auto-detecting HFC era tags or Dijkstra layout features and defaulting to [CardanoEra.CONWAY] otherwise.
     *
     * @param bytes Complete CBOR-encoded transaction bytes.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [bytes] is malformed, has trailing data, or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(bytes: ByteArray): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes)

    /**
     * Decodes a complete standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under explicit [config], auto-detecting the era and defaulting to [CardanoEra.CONWAY] otherwise.
     *
     * @param bytes Complete CBOR-encoded transaction bytes.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [bytes] is malformed, has trailing data, or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = config)

    /**
     * Decodes a complete standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under [era] rules.
     *
     * @param bytes Complete CBOR-encoded transaction bytes.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = null)

    /**
     * Decodes a complete standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under [era] rules and custom [config].
     *
     * @param bytes Complete CBOR-encoded transaction bytes.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = config)

    /**
     * Decodes a complete standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer],
     * advancing the buffer position to its limit and auto-detecting the era.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [buffer] is malformed, has trailing data, or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer)

    /**
     * Decodes a complete standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under explicit [config], advancing the buffer position to its limit and auto-detecting the era.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [buffer] is malformed, has trailing data, or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = config)

    /**
     * Decodes a complete standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under [era] rules, advancing the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = null)

    /**
     * Decodes a complete standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under [era] rules and custom [config], advancing the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = config)

    /**
     * Decodes the first standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes],
     * ignoring any trailing bytes and auto-detecting the era.
     *
     * @param bytes CBOR bytes starting with an encoded transaction.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(bytes: ByteArray): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under explicit [config], ignoring any trailing bytes and auto-detecting the era.
     *
     * @param bytes CBOR bytes starting with an encoded transaction.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under [era] rules, ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [bytes]
     * under [era] rules and custom [config], ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer],
     * advancing the buffer position past the consumed transaction while leaving trailing bytes unread.
     *
     * @param buffer Readable buffer starting with an encoded transaction.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under explicit [config], advancing the buffer position past the consumed transaction.
     *
     * @param buffer Readable buffer starting with an encoded transaction.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under [era] rules, advancing the buffer position past the consumed transaction.
     *
     * @param buffer Readable buffer starting with an encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) from [buffer]
     * under [era] rules and custom [config], advancing the buffer position past the consumed transaction.
     *
     * @param buffer Readable buffer starting with an encoded transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed
     * or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes a standalone [CborDataItem] transaction (or HFC-wrapped `[hfc_tag, tx]` envelope),
     * auto-detecting HFC era tags or Dijkstra layout features and defaulting to [CardanoEra.CONWAY].
     *
     * @param item Parsed CBOR transaction tuple or HFC wrapper.
     * @return Decoded [CardanoTransaction].
     * @throws CborException If [item] is malformed or represents an unsupported Byron transaction.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromDataItem(item: CborDataItem): CardanoTransaction {
        if (item is CborArray && item.tag == null && item.size == 2 && item[0] is CborInteger) {
            val tagEra = parseHfcTagEra(item[0], "CardanoTransaction.hfcTag")
            if (tagEra == CardanoEra.BYRON) {
                throw CborException("Byron transactions are not supported by CardanoTransactionReader")
            }
            val inner = unwrapTag24IfPresent(item[1], tagEra)
            return decodeTuple(inner, tagEra)
        }
        val detectedEra = inferUnwrappedTxEra(item)
        return decodeTuple(item, detectedEra)
    }

    /**
     * Decodes a standalone [CborDataItem] transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope)
     * under [era] rules.
     *
     * @param item Parsed CBOR transaction tuple or HFC wrapper.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Decoded [CardanoTransaction].
     * @throws CborException If [era] is [CardanoEra.BYRON], if an HFC wrapper tag mismatches [era],
     * or if [item] is malformed.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromDataItem(
        item: CborDataItem,
        era: CardanoEra,
    ): CardanoTransaction {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader")
        }
        if (item is CborArray && item.tag == null && item.size == 2 && item[0] is CborInteger) {
            val tagEra = parseHfcTagEra(item[0], "CardanoTransaction.hfcTag")
            if (tagEra != era) {
                throw CborException("Expected $era HFC transaction wrapper, got $tagEra")
            }
            val inner = unwrapTag24IfPresent(item[1], era)
            return decodeTuple(inner, era)
        }
        return decodeTuple(item, era)
    }

    /**
     * Decodes a complete mempool transaction from [bytes] under [era] rules (for [CardanoEra.DIJKSTRA],
     * strictly enforces `mempool_transaction` layout `[body, wits, aux/nil]` or `[body, wits, true, aux/nil]`).
     *
     * @param bytes Complete CBOR-encoded mempool transaction bytes.
     * @param era Target Shelley through Dijkstra ledger era (defaults to [CardanoEra.DIJKSTRA]).
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era)

    /**
     * Decodes a complete Dijkstra mempool transaction from [bytes] under custom [config].
     *
     * @param bytes Complete CBOR-encoded Dijkstra mempool transaction bytes.
     * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [bytes] is malformed, has trailing data, sets `is_valid` to `false`,
     * or violates Dijkstra `mempool_transaction` rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, CardanoEra.DIJKSTRA, explicitConfig = config)

    /**
     * Decodes a complete mempool transaction from [bytes] under [era] rules and custom [config].
     *
     * @param bytes Complete CBOR-encoded mempool transaction bytes.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era, explicitConfig = config)

    /**
     * Decodes a complete mempool transaction from [buffer] under [era] rules, advancing the buffer position
     * to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era (defaults to [CardanoEra.DIJKSTRA]).
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era)

    /**
     * Decodes a complete Dijkstra mempool transaction from [buffer] under custom [config], advancing the
     * buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded Dijkstra mempool transaction.
     * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [buffer] is malformed, has trailing data, sets `is_valid` to `false`,
     * or violates Dijkstra `mempool_transaction` rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, CardanoEra.DIJKSTRA, explicitConfig = config)

    /**
     * Decodes a complete mempool transaction from [buffer] under [era] rules and custom [config], advancing
     * the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era, explicitConfig = config)

    /**
     * Decodes the first mempool transaction from [bytes] under [era] rules, ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era (defaults to [CardanoEra.DIJKSTRA]).
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        bytes: ByteArray,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first Dijkstra mempool transaction from [bytes] under custom [config], ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded Dijkstra mempool transaction.
     * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed, sets `is_valid` to `false`,
     * or violates Dijkstra `mempool_transaction` rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(
            bytes = bytes,
            era = CardanoEra.DIJKSTRA,
            explicitConfig = config,
            requireFullInput = false,
        )

    /**
     * Decodes the first mempool transaction from [bytes] under [era] rules and custom [config], ignoring trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(
            bytes = bytes,
            era = era,
            explicitConfig = config,
            requireFullInput = false,
        )

    /**
     * Decodes the first mempool transaction from [buffer] under [era] rules, advancing the buffer position
     * past the consumed transaction while leaving trailing bytes unread.
     *
     * @param buffer Readable buffer starting with an encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era (defaults to [CardanoEra.DIJKSTRA]).
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        buffer: LongByteBuffer,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes the first Dijkstra mempool transaction from [buffer] under custom [config], advancing the
     * buffer position past the consumed transaction while leaving trailing bytes unread.
     *
     * @param buffer Readable buffer starting with an encoded Dijkstra mempool transaction.
     * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If the leading transaction is malformed, sets `is_valid` to `false`,
     * or violates Dijkstra `mempool_transaction` rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(
            buffer = buffer,
            era = CardanoEra.DIJKSTRA,
            explicitConfig = config,
            requireFullInput = false,
        )

    /**
     * Decodes the first mempool transaction from [buffer] under [era] rules and custom [config], advancing
     * the buffer position past the consumed transaction while leaving trailing bytes unread.
     *
     * @param buffer Readable buffer starting with an encoded mempool transaction.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Decoded [CardanoTransaction] wrapped in [KeepRaw].
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading transaction is malformed,
     * sets `is_valid` to `false`, or violates [era] mempool layout rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(
            buffer = buffer,
            era = era,
            explicitConfig = config,
            requireFullInput = false,
        )

    /**
     * Decodes a mempool transaction [CborDataItem] under [era] rules, rejecting `is_valid = false`.
     *
     * @param item Parsed CBOR mempool transaction tuple.
     * @param era Target Shelley through Dijkstra ledger era (defaults to [CardanoEra.DIJKSTRA]).
     * @return Decoded [CardanoTransaction] with [CardanoTransaction.isValid] equal to `true`.
     * @throws CborException If [era] is [CardanoEra.BYRON], if `is_valid` is `false`, or if [item] violates [era] mempool rules.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun fromMempoolDataItem(
        item: CborDataItem,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): CardanoTransaction {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron transactions are not supported by CardanoTransactionReader")
        }
        if (era >= CardanoEra.DIJKSTRA) {
            return DijkstraTransaction.fromMempoolDataItem(item).toCardanoTransaction()
        }
        val tx = decodeTuple(item, era)
        if (!tx.isValid) {
            throw CborException("Value `false` is not allowed for `is_valid` in $era mempool transaction")
        }
        return tx
    }

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block or HFC-wrapped `[hfc_tag, block]`
     * envelope, selecting the era-appropriate [CborDecoderConfig] before parsing the block.
     *
     * @param bytes Complete CBOR-encoded block or HFC block envelope bytes.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [bytes] is malformed, has trailing data, represents a Byron block,
     * or fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(bytes: ByteArray): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = null)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block or HFC-wrapped `[hfc_tag, block]`
     * envelope using an explicit [config].
     *
     * @param bytes Complete CBOR-encoded block or HFC block envelope bytes.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [bytes] is malformed, has trailing data, represents a Byron block,
     * or fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = config)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) under [era] rules.
     *
     * @param bytes Complete CBOR-encoded block or HFC block envelope bytes.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * or violates [era] block rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, era.readerDecoderConfig)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) under [era] rules and custom [config].
     *
     * @param bytes Complete CBOR-encoded block or HFC block envelope bytes.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [bytes] is malformed, has trailing data,
     * or violates [era] block rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, config)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block or HFC-wrapped `[hfc_tag, block]`
     * envelope in [buffer], advancing the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded block or HFC block envelope.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [buffer] is malformed, has trailing data, represents a Byron block,
     * or fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(buffer: LongByteBuffer): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = null)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block or HFC-wrapped `[hfc_tag, block]`
     * envelope in [buffer] using an explicit [config], advancing the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded block or HFC block envelope.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [buffer] is malformed, has trailing data, represents a Byron block,
     * or fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = config)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [buffer] under [era] rules, advancing the buffer position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * or violates [era] block rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, era.readerDecoderConfig)

    /**
     * Decodes all transactions from a complete Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [buffer] under [era] rules and custom [config], advancing the buffer
     * position to its limit.
     *
     * @param buffer Readable buffer containing a complete CBOR-encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if [buffer] is malformed, has trailing data,
     * or violates [era] block rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, config)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or HFC-wrapped `[hfc_tag, block]`
     * envelope) in [bytes], ignoring any trailing bytes after the block.
     *
     * @param bytes CBOR bytes starting with an encoded block or HFC block envelope.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If the leading block is malformed, represents a Byron block, or fails validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(bytes: ByteArray): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or HFC-wrapped `[hfc_tag, block]`
     * envelope) in [bytes] under explicit [config], ignoring any trailing bytes after the block.
     *
     * @param bytes CBOR bytes starting with an encoded block or HFC block envelope.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If the leading block is malformed, represents a Byron block, or fails validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [bytes] under [era] rules, ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading block is malformed or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, era.readerDecoderConfig, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [bytes] under [era] rules and custom [config], ignoring any trailing bytes.
     *
     * @param bytes CBOR bytes starting with an encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading block is malformed or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, config, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or HFC-wrapped `[hfc_tag, block]`
     * envelope) in [buffer], advancing the buffer position past the consumed block while leaving trailing bytes unread.
     *
     * @param buffer Readable buffer starting with an encoded block or HFC block envelope.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If the leading block is malformed, represents a Byron block, or fails validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(buffer: LongByteBuffer): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = null, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or HFC-wrapped `[hfc_tag, block]`
     * envelope) in [buffer] under explicit [config], advancing the buffer position past the consumed block.
     *
     * @param buffer Readable buffer starting with an encoded block or HFC block envelope.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If the leading block is malformed, represents a Byron block, or fails validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [buffer] under [era] rules, advancing the buffer position past the consumed block.
     *
     * @param buffer Readable buffer starting with an encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading block is malformed or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, era.readerDecoderConfig, requireFullInput = false)

    /**
     * Decodes all transactions from the first Shelley through Dijkstra block (or matching HFC-wrapped
     * `[hfc_tag, block]` envelope) in [buffer] under [era] rules and custom [config], advancing the buffer
     * position past the consumed block.
     *
     * @param buffer Readable buffer starting with an encoded block or HFC block envelope.
     * @param era Target Shelley through Dijkstra ledger era.
     * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the leading block.
     * @throws CborException If [era] is [CardanoEra.BYRON], or if the leading block is malformed or violates [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, config, requireFullInput = false)

    /**
     * Decodes all transactions from a parsed Shelley through Dijkstra block [CborDataItem] or HFC `[hfc_tag, block]` envelope.
     *
     * Automatically unwraps CBOR Tag 24 embedded blocks (`#6.24(block)`), HFC Tag 24 envelopes
     * (`[hfc_tag, #6.24(block)]`), and BlockFetch wire frames (`[4, #6.24([hfc_tag, block])]`), while rejecting
     * Byron blocks.
     *
     * @param item Parsed CBOR block, Tag 24 embedded block, HFC envelope, or BlockFetch frame.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [item] represents a Byron block, uses an unsupported block arity or unknown HFC tag,
     * or fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromBlockDataItem(item: CborDataItem): List<CardanoTransaction> =
        fromBlockDataItemIterative(item, expectedEra = null, explicitConfig = null)

    /**
     * Decodes all transactions from a parsed Shelley through Dijkstra block [CborDataItem] (or matching HFC
     * `[hfc_tag, block]` envelope) under [era] rules.
     *
     * Unwraps `#6.24(block)`, `[hfc_tag, #6.24(block)]`, and BlockFetch `[4, #6.24([hfc_tag, block])]` wire
     * wrappers, rejecting Byron blocks and HFC era mismatches.
     *
     * @param item Parsed CBOR block, Tag 24 embedded block, HFC envelope, or BlockFetch frame.
     * @param era Target Shelley through Dijkstra ledger era.
     * @return Ordered list of decoded [CardanoTransaction] instances contained in the block.
     * @throws CborException If [era] is [CardanoEra.BYRON], if an HFC wrapper tag mismatches [era],
     * or if [item] fails block or transaction validation.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromBlockDataItem(
        item: CborDataItem,
        era: CardanoEra,
    ): List<CardanoTransaction> = fromBlockDataItemIterative(item, expectedEra = era, explicitConfig = era.readerDecoderConfig)

    private fun fromBlockDataItemIterative(
        item: CborDataItem,
        expectedEra: CardanoEra?,
        explicitConfig: CborDecoderConfig?,
    ): List<CardanoTransaction> {
        if (expectedEra == CardanoEra.BYRON) {
            throw CborException("Byron blocks are not supported by CardanoTransactionReader")
        }
        var currentItem = item
        var accumulatedDepth = 0
        var unwrappedEnvelopes = 0
        var sawChunkedTag24 = false

        while (true) {
            if (currentItem.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                val nextDepth = accumulatedDepth + 1
                val probeEra = expectedEra ?: CardanoEra.BYRON
                val baseConfig = explicitConfig ?: probeEra.readerDecoderConfig
                val stepConfig = KeepRaw.reduceNestingDepth(baseConfig, nextDepth)
                unwrappedEnvelopes++
                if (unwrappedEnvelopes > MAX_BLOCK_TAG24_ENVELOPES) {
                    throw CborException(
                        "Maximum nested CBOR Tag 24 (#6.24) block envelopes ($MAX_BLOCK_TAG24_ENVELOPES) exceeded",
                    )
                }
                if ((currentItem as? CborByteString)?.chunked == true) {
                    if (expectedEra?.requireDefiniteTag24Bytes == true || explicitConfig?.allowIndefiniteLength == false) {
                        throw CborException(
                            if (explicitConfig?.allowIndefiniteLength == false) {
                                "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                            } else {
                                "$expectedEra embedded CBOR (#6.24) requires a definite-length byte string"
                            },
                        )
                    }
                    sawChunkedTag24 = true
                }
                currentItem = unwrapTag24IfPresent(currentItem, probeEra, stepConfig)
                accumulatedDepth = nextDepth
                continue
            }

            if (currentItem.tag != null) {
                throw CborException("Unexpected CBOR tag #${currentItem.tag!!.ulongValue} on CardanoBlock")
            }
            val blockContext = if (expectedEra != null) "$expectedEra Block" else "CardanoBlock"
            val arr = requireArray(currentItem, blockContext)
            if (arr.size == 2 && arr[0] is CborInteger) {
                val tagU64 = requireUintULong(arr[0], "CardanoBlock.hfcTag")
                if (arr[1].tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                    val outerEraOrNull = if (tagU64 <= 8uL) CardanoEra.fromHfcBlockTag(tagU64.toInt()) else null
                    if (outerEraOrNull == null && tagU64 != 4uL) {
                        parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                    }
                    val nextDepth = accumulatedDepth + 2
                    val probeEra =
                        if (expectedEra != null) {
                            if (tagU64 == 4uL && expectedEra != CardanoEra.MARY) CardanoEra.BYRON else expectedEra
                        } else {
                            outerEraOrNull?.takeIf { it != CardanoEra.CONWAY } ?: CardanoEra.BYRON
                        }
                    val baseConfig = explicitConfig ?: probeEra.readerDecoderConfig
                    val stepConfig = KeepRaw.reduceNestingDepth(baseConfig, nextDepth)
                    unwrappedEnvelopes++
                    if (unwrappedEnvelopes > MAX_BLOCK_TAG24_ENVELOPES) {
                        throw CborException(
                            "Maximum nested CBOR Tag 24 (#6.24) block envelopes ($MAX_BLOCK_TAG24_ENVELOPES) exceeded",
                        )
                    }
                    if ((arr[1] as? CborByteString)?.chunked == true) {
                        if (expectedEra?.requireDefiniteTag24Bytes == true || explicitConfig?.allowIndefiniteLength == false) {
                            throw CborException(
                                if (explicitConfig?.allowIndefiniteLength == false) {
                                    "Indefinite-length CBOR Tag 24 (#6.24) byte string is not allowed when allowIndefiniteLength=false"
                                } else {
                                    "$expectedEra embedded CBOR (#6.24) requires a definite-length byte string"
                                },
                            )
                        }
                        sawChunkedTag24 = true
                    }
                    val inner = unwrapTag24IfPresent(arr[1], probeEra, stepConfig)
                    accumulatedDepth = nextDepth
                    if (inner is CborArray && inner.tag == null && inner.size == 2 && inner[0] is CborInteger) {
                        currentItem = inner
                        continue
                    }
                    val tagEra = outerEraOrNull ?: parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                    if (tagEra == CardanoEra.BYRON) {
                        throw CborException("Byron blocks are not supported by CardanoTransactionReader")
                    }
                    if (expectedEra != null && tagEra != expectedEra) {
                        throw CborException("Expected $expectedEra HFC block wrapper, got $tagEra")
                    }
                    if (tagEra.requireDefiniteTag24Bytes && sawChunkedTag24) {
                        throw CborException("$tagEra embedded CBOR (#6.24) requires a definite-length byte string")
                    }
                    return decodeUnwrappedBlockTransactions(inner, expectedEra ?: tagEra)
                }
                val tagEra = parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                if (tagEra == CardanoEra.BYRON) {
                    throw CborException("Byron blocks are not supported by CardanoTransactionReader")
                }
                if (expectedEra != null && tagEra != expectedEra) {
                    throw CborException("Expected $expectedEra HFC block wrapper, got $tagEra")
                }
                if (tagEra.requireDefiniteTag24Bytes && sawChunkedTag24) {
                    throw CborException("$tagEra embedded CBOR (#6.24) requires a definite-length byte string")
                }
                return decodeUnwrappedBlockTransactions(arr[1], expectedEra ?: tagEra)
            }
            val resolvedEra =
                expectedEra
                    ?: when (arr.size) {
                        2 -> CardanoEra.DIJKSTRA
                        4 -> CardanoEra.SHELLEY
                        5 -> CardanoEra.CONWAY
                        else -> throw CborException("Unsupported unwrapped Cardano block arity: ${arr.size}")
                    }
            if (resolvedEra.requireDefiniteTag24Bytes && sawChunkedTag24) {
                throw CborException("$resolvedEra embedded CBOR (#6.24) requires a definite-length byte string")
            }
            return decodeUnwrappedBlockTransactions(arr, resolvedEra)
        }
    }

    private fun decodeUnwrappedBlockTransactions(
        blockItem: CborDataItem,
        era: CardanoEra,
    ): List<CardanoTransaction> {
        if (era >= CardanoEra.DIJKSTRA) {
            val dijkstraBlock = DijkstraBlock.fromDataItem(blockItem)
            return dijkstraBlock.blockBody.transactions.map { it.value.toCardanoTransaction() }
        }
        val expectedArity = if (era >= CardanoEra.ALONZO) 5 else 4
        val blockArr = requireArray(blockItem, "$era Block", minSize = expectedArity, maxSize = expectedArity)
        ShelleyFamilyBlockHeader.fromDataItem(blockArr[0], era)
        val txBodies = requireArray(blockArr[1], "$era Block.transactionBodies")
        val witnessSets = requireArray(blockArr[2], "$era Block.transactionWitnessSets")
        if (txBodies.size != witnessSets.size) {
            throw CborException(
                "$era Block transaction_bodies count (${txBodies.size}) != transaction_witness_sets count (${witnessSets.size})",
            )
        }
        val auxMapItem = requireMap(blockArr[3], "$era Block.auxiliaryDataSet")
        requireNoDuplicateMapEntriesForEra(auxMapItem, era, "Block.auxiliaryDataSet")
        val auxByTxIndex = HashMap<Int, KeepRaw<CardanoAuxiliaryData>>(auxMapItem.size)
        val txCountU64 = txBodies.size.toULong()
        for ((keyItem, auxItem) in auxMapItem.entryPairs) {
            requireNoDuplicateMapKeysDeepForEra(keyItem, era, "Block.auxiliaryDataSet.key")
            val txIdxU64 = requireUintULong(keyItem, "$era Block.auxiliaryDataSet.txIndex")
            if (txIdxU64 >= txCountU64) {
                throw CborException("$era Block.auxiliaryDataSet index $txIdxU64 out of range 0..<${txBodies.size}")
            }
            val txIdx = txIdxU64.toInt()
            if (auxByTxIndex.containsKey(txIdx)) {
                throw CborException("Duplicate auxiliary_data_set transaction index $txIdx in $era Block")
            }
            if (!isCborNull(auxItem)) {
                auxByTxIndex[txIdx] =
                    KeepRaw.fromDataItem(auxItem, era) { CardanoAuxiliaryData.fromDataItem(it, era) }
            }
        }
        val invalidIndices =
            if (blockArr.size == 5) {
                val invalidArr = requireArray(blockArr[4], "$era Block.invalidTransactions")
                val set = HashSet<Int>(invalidArr.size)
                for (invItem in invalidArr) {
                    val idxU64 = requireUintULong(invItem, "$era Block.invalidTransactions.txIndex")
                    if (idxU64 >= txCountU64) {
                        throw CborException("$era Block.invalidTransactions index $idxU64 out of range 0..<${txBodies.size}")
                    }
                    set.add(idxU64.toInt())
                }
                set
            } else {
                emptySet()
            }

        val out = ArrayList<CardanoTransaction>(txBodies.size)
        for (i in 0 until txBodies.size) {
            val bodyKeepRaw = KeepRaw.fromDataItem(txBodies[i], era) { CardanoTxBody.fromDataItem(it, era) }
            val wits = CardanoWitnessSet.fromDataItem(witnessSets[i], era)
            out.add(
                CardanoTransaction(
                    era = era,
                    body = bodyKeepRaw,
                    witnessSet = wits,
                    auxiliaryData = auxByTxIndex[i],
                    isValid = i !in invalidIndices,
                ),
            )
        }
        return out
    }

    private fun decodeTuple(
        item: CborDataItem,
        era: CardanoEra,
    ): CardanoTransaction {
        if (era >= CardanoEra.DIJKSTRA) {
            val arr = requireArray(item, "Dijkstra transaction", minSize = 3, maxSize = 4)
            return if (arr.size == 4 && isUntaggedBool(arr[3])) {
                DijkstraTransaction.fromBlockDataItem(arr).toCardanoTransaction()
            } else {
                DijkstraTransaction.fromMempoolDataItem(arr).toCardanoTransaction()
            }
        }
        val maxArity = if (era >= CardanoEra.ALONZO) 4 else 3
        val arr = requireArray(item, "$era transaction", minSize = 3, maxSize = maxArity)
        val body = KeepRaw.fromDataItem(arr[0], era) { CardanoTxBody.fromDataItem(it, era) }
        val wits = CardanoWitnessSet.fromDataItem(arr[1], era)
        val (isValid, auxItem) =
            if (arr.size == 4) {
                val flag = requireBool(arr[2], "$era transaction.isValid")
                flag to arr[3]
            } else {
                if (isUntaggedBool(arr[2])) {
                    throw CborException("$era 3-element transaction expects auxiliary_data/nil at index 2, got ${arr[2]}")
                }
                true to arr[2]
            }
        val aux =
            if (isCborNull(auxItem)) {
                null
            } else {
                KeepRaw.fromDataItem(auxItem, era) { CardanoAuxiliaryData.fromDataItem(it, era) }
            }
        return CardanoTransaction(era = era, body = body, witnessSet = wits, auxiliaryData = aux, isValid = isValid)
    }

    private fun inferUnwrappedTxEra(item: CborDataItem): CardanoEra {
        val arr = item as? CborArray ?: return CardanoEra.CONWAY
        if (arr.size == 4 && isUntaggedBool(arr[3])) {
            return CardanoEra.DIJKSTRA
        }
        val bodyMap = arr.getOrNull(0) as? CborMap
        if (bodyMap != null) {
            for (dijkstraKey in CardanoTxBody.DIJKSTRA_ONLY_KEYS) {
                if (bodyMap.containsKey(CborInteger(dijkstraKey))) {
                    return CardanoEra.DIJKSTRA
                }
            }
            val field14 = bodyMap[CborInteger(14)] as? CborArray
            if (field14 != null && field14.isNotEmpty() && field14[0] is CborArray) {
                return CardanoEra.DIJKSTRA
            }
        }
        val witsMap = arr.getOrNull(1) as? CborMap
        if (witsMap != null && witsMap.containsKey(CborInteger(8))) {
            return CardanoEra.DIJKSTRA
        }
        val auxCandidate = if (arr.size == 4) arr[3] else arr.getOrNull(2)
        if (auxCandidate is CborMap && auxCandidate.tag?.ulongValue == CborTag.EXPLICIT_MAP.toULong() &&
            auxCandidate.containsKey(CborInteger(5))
        ) {
            return CardanoEra.DIJKSTRA
        }
        return CardanoEra.CONWAY
    }

    @JvmSynthetic
    internal fun parseHfcTagEra(
        tagItem: CborDataItem,
        context: String,
    ): CardanoEra {
        val tagU64 = requireUintULong(tagItem, context)
        if (tagU64 > Int.MAX_VALUE.toULong()) {
            throw CborException("Unknown Cardano HFC block tag: $tagU64")
        }
        return try {
            CardanoEra.fromHfcBlockTag(tagU64.toInt())
        } catch (e: IllegalArgumentException) {
            throw CborException(e.message ?: "Unknown Cardano HFC block tag: $tagU64", cause = e)
        }
    }

    @JvmSynthetic
    internal fun unwrapTag24IfPresent(
        payload: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig = era.readerDecoderConfig,
    ): CborDataItem = CardanoStreamDecoders.unwrapTag24SinglePass(payload, era, CardanoConfigCache.toPlutusTokenConfig(config))

    private fun isUntaggedBool(item: CborDataItem): Boolean =
        item is CborSimpleValue &&
            item.tag == null &&
            (item.cborSimpleValueType == CborSimpleValueType.TRUE || item.cborSimpleValueType == CborSimpleValueType.FALSE)
}

@JvmSynthetic
internal fun extractRawFields(
    map: CborMap,
    era: CardanoEra? = null,
    plutusBodyFields: Boolean = false,
): Map<Long, CborDataItem> =
    CardanoStreamDecoders.extractDetachedRawFields(map, era, plutusBodyFields)

internal const val MAX_UINT32: Long = 0xffffffffL
private val LONG_MAX_BIGINT: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)

@JvmSynthetic
internal fun ulongToBigInteger(u64: ULong): BigInteger =
    if (u64 <= Long.MAX_VALUE.toULong()) {
        BigInteger.valueOf(u64.toLong())
    } else {
        BigInteger.valueOf(u64.toLong() and Long.MAX_VALUE).setBit(63)
    }

@JvmSynthetic
internal fun validateUint64BigInt(
    value: BigInteger,
    context: String,
): BigInteger {
    if (value < BigInteger.ZERO || value > CborInteger.MAX_VALUE) {
        throw CborException("$context must be in 0..2^64-1, got $value")
    }
    return value
}

@JvmSynthetic
internal fun validatePositiveCoinBigInt(
    value: BigInteger,
    context: String,
): BigInteger {
    if (value <= BigInteger.ZERO || value > CborInteger.MAX_VALUE) {
        throw CborException("$context positive_coin must be in 1..2^64-1, got $value")
    }
    return value
}

@JvmSynthetic
internal fun nonNegativeLongToBigInt(
    value: Long,
    context: String,
): BigInteger {
    if (value < 0L) {
        throw CborException("$context must be non-negative, got $value")
    }
    return BigInteger.valueOf(value)
}

@JvmSynthetic
internal fun positiveLongToBigInt(
    value: Long,
    context: String,
): BigInteger {
    if (value <= 0L) {
        throw CborException("$context positive_coin must be > 0, got $value")
    }
    return BigInteger.valueOf(value)
}

@JvmSynthetic
internal fun uint64ExactLong(
    value: BigInteger,
    context: String,
): Long {
    if (value < BigInteger.ZERO || value > LONG_MAX_BIGINT) {
        throw CborException("$context ($value) overflows signed Long (0..${Long.MAX_VALUE})")
    }
    return value.toLong()
}

@JvmSynthetic
internal fun validateDirectDepositsMap(
    deposits: Map<String, BigInteger>?,
    context: String,
): Map<String, BigInteger>? {
    if (deposits == null) return null
    val copy = LinkedHashMap<String, BigInteger>(deposits.size)
    for ((acct, coin) in deposits) {
        copy[acct] = validateUint64BigInt(coin, "$context[$acct]")
    }
    return Collections.unmodifiableMap(copy)
}

@JvmSynthetic
internal fun requireBoundedInt(
    item: CborDataItem,
    min: Int,
    max: Int,
    context: String,
): Int {
    val u64 = requireUintULong(item, context)
    if (u64 < min.toULong() || u64 > max.toULong()) {
        throw CborException("Invalid $context $u64 (expected $min..$max)")
    }
    return u64.toInt()
}

@JvmSynthetic
internal fun isCborNull(item: CborDataItem): Boolean =
    item is CborSimpleValue && item.tag == null && item.cborSimpleValueType == CborSimpleValueType.NULL

@JvmSynthetic
internal fun requireBool(
    item: CborDataItem,
    context: String,
): Boolean {
    val simple = item as? CborSimpleValue ?: throw CborException("$context expected CBOR boolean, got ${item.majorType}")
    if (simple.tag != null) {
        throw CborException("$context expected untagged CBOR boolean, got tag ${simple.tag}")
    }
    return when (simple.cborSimpleValueType) {
        CborSimpleValueType.TRUE -> true
        CborSimpleValueType.FALSE -> false
        else -> throw CborException("$context expected CBOR boolean, got $simple")
    }
}

@JvmSynthetic
internal fun requireArray(
    item: CborDataItem,
    context: String,
    minSize: Int = 0,
    maxSize: Int = Int.MAX_VALUE,
    allowedTag: ULong? = null,
): CborArray {
    val arr = item as? CborArray ?: throw CborException("$context expected CBOR array, got ${item.majorType}")
    val tag = arr.tag
    if (tag != null && (allowedTag == null || tag.ulongValue != allowedTag || tag.tag != null)) {
        throw CborException("$context expected untagged CBOR array, got tag=$tag")
    }
    if (arr.size < minSize || arr.size > maxSize) {
        throw CborException("$context expected array size in $minSize..$maxSize, got ${arr.size}")
    }
    return arr
}

@JvmSynthetic
internal fun requireMap(
    item: CborDataItem,
    context: String,
): CborMap {
    val map = item as? CborMap ?: throw CborException("$context expected CBOR map, got ${item.majorType}")
    if (map.tag != null) {
        throw CborException("$context expected untagged CBOR map, got tag=${map.tag}")
    }
    return map
}

@JvmSynthetic
internal fun requireCoinBigInt(
    item: CborDataItem,
    context: String,
): BigInteger {
    val intItem = item as? CborInteger ?: throw CborException("$context expected CBOR integer, got ${item.majorType}")
    if (intItem.tag != null || intItem.majorType != CborMajorType.POSITIVE_INTEGER) {
        throw CborException("$context expected untagged unsigned 64-bit integer, got $intItem")
    }
    return intItem.value
}

@JvmSynthetic
internal fun requirePositiveCoinBigInt(
    item: CborDataItem,
    context: String,
): BigInteger {
    val coin = requireCoinBigInt(item, context)
    if (coin <= BigInteger.ZERO) {
        throw CborException("$context positive_coin must be > 0, got $coin")
    }
    return coin
}

@JvmSynthetic
internal fun requireUintULong(
    item: CborDataItem,
    context: String,
): ULong {
    val intItem = item as? CborInteger ?: throw CborException("$context expected CBOR integer, got ${item.majorType}")
    if (intItem.tag != null || intItem.majorType != CborMajorType.POSITIVE_INTEGER) {
        throw CborException("$context expected untagged unsigned 64-bit integer, got $intItem")
    }
    return intItem.ulongValue
}

@JvmSynthetic
internal fun requireUint(
    item: CborDataItem,
    context: String,
): Long = requireUintULong(item, context).toLong()

@JvmSynthetic
internal fun requireUint32(
    item: CborDataItem,
    context: String,
): Long {
    val value = requireCoinBigInt(item, context)
    if (value > BigInteger.valueOf(MAX_UINT32)) {
        throw CborException("$context expected uint32 (0..$MAX_UINT32), got $value")
    }
    return value.toLong()
}

@JvmSynthetic
internal fun requireInt64NonNegative(
    item: CborDataItem,
    context: String,
): Long {
    val value = requireCoinBigInt(item, context)
    if (value > BigInteger.valueOf(Long.MAX_VALUE)) {
        throw CborException("$context expected 0..${Long.MAX_VALUE}, got $value")
    }
    return value.toLong()
}

@JvmSynthetic
internal fun requireBytes(
    item: CborDataItem,
    context: String,
    expectedSize: Int? = null,
): ByteArray {
    val bstr = item as? CborByteString ?: throw CborException("$context expected CBOR byte string, got ${item.majorType}")
    if (bstr.tag != null) {
        throw CborException("$context expected untagged CBOR byte string, got tag=${bstr.tag}")
    }
    val bytes = if (bstr.chunked) bstr.unchunked().longByteBuffer.toByteArray() else bstr.longByteBuffer.toByteArray()
    if (expectedSize != null) {
        checkHashSize(bytes, expectedSize, context)
    }
    return bytes
}

@JvmSynthetic
internal fun checkHashSize(
    bytes: ByteArray,
    expectedSize: Int,
    context: String,
) {
    if (bytes.size != expectedSize) {
        throw CborException("$context expected $expectedSize bytes, got ${bytes.size}")
    }
}

@JvmSynthetic
internal fun requireNoDuplicateMapEntriesForEra(
    map: CborMap,
    era: CardanoEra,
    context: String,
) {
    if (era.decoderConfig.duplicateMapKeyPolicy != technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT) {
        return
    }
    if (map.entryPairs.size != map.size) {
        throw CborException("Duplicate map key in $era $context")
    }
    if (!Cbor.hasRetainedDuplicatePairs(map) && mapHasCollapsedWireEntries(map)) {
        throw CborException("Duplicate map key in $era $context")
    }
}

@JvmSynthetic
internal fun requireNoDuplicateMapKeysDeepForEra(
    root: CborDataItem,
    era: CardanoEra,
    context: String,
) {
    if (era.decoderConfig.duplicateMapKeyPolicy != technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT) {
        return
    }
    if (root !is CborMap && root !is CborArray) return
    val stack = ArrayDeque<CborDataItem>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        when (val cur = stack.removeLast()) {
            is CborMap -> {
                requireNoDuplicateMapEntriesForEra(cur, era, context)
                for ((k, v) in cur.entryPairs) {
                    if (k is CborMap || k is CborArray) stack.addLast(k)
                    if (v is CborMap || v is CborArray) stack.addLast(v)
                }
            }
            is CborArray -> {
                for (elem in cur) {
                    if (elem is CborMap || elem is CborArray) stack.addLast(elem)
                }
            }
            else -> {}
        }
    }
}

@JvmSynthetic
internal fun mapHasCollapsedWireEntries(map: CborMap): Boolean {
    val rawSlice = Cbor.rawSliceOrNull(map) ?: return false
    val rem = rawSlice.remaining()
    if (rem < 5L) return false
    val wireCount = readWireMapEntryCountOrNegative(rawSlice)
    if (wireCount >= 0L) {
        return wireCount != map.size.toLong()
    }
    val scanCfg = CardanoConfigCache.keepAllConfig(CardanoEra.BYRON.decoderConfig)
    return CardanoParserPool.withBorrowedParser(rawSlice, scanCfg) { parser ->
        var tok = parser.nextTokenBlocking() ?: return@withBorrowedParser false
        while (tok == technology.westberg.kotlinx.cbor.CborTokenType.TAG) {
            tok = parser.nextTokenBlocking() ?: return@withBorrowedParser false
        }
        if (tok != technology.westberg.kotlinx.cbor.CborTokenType.START_MAP) return@withBorrowedParser false
        if (!parser.isCurrentIndefinite) {
            return@withBorrowedParser parser.currentLength != map.size.toLong()
        }
        var count = 0L
        while (true) {
            val kTok = parser.nextTokenBlocking() ?: return@withBorrowedParser false
            if (kTok == technology.westberg.kotlinx.cbor.CborTokenType.END_MAP) break
            parser.skipChildrenUnvalidatedBlocking()
            parser.nextTokenBlocking() ?: return@withBorrowedParser false
            parser.skipChildrenUnvalidatedBlocking()
            count++
        }
        count != map.size.toLong()
    }
}

private fun readWireMapEntryCountOrNegative(rawSlice: LongByteBuffer): Long {
    var pos = rawSlice.position()
    val lim = rawSlice.limit()
    while (pos < lim) {
        val ib = rawSlice.get(pos).toInt() and 0xff
        val major = ib ushr 5
        val ai = ib and 0x1f
        if (major == 6) {
            pos +=
                when {
                    ai < 24 -> 1L
                    ai == 24 -> 2L
                    ai == 25 -> 3L
                    ai == 26 -> 5L
                    ai == 27 -> 9L
                    else -> return -1L
                }
            continue
        }
        if (major != 5) return -1L
        return when {
            ai < 24 -> ai.toLong()
            ai == 24 -> if (pos + 2L <= lim) (rawSlice.get(pos + 1L).toInt() and 0xff).toLong() else -1L
            ai == 25 ->
                if (pos + 3L <= lim) {
                    (((rawSlice.get(pos + 1L).toInt() and 0xff) shl 8) or (rawSlice.get(pos + 2L).toInt() and 0xff)).toLong()
                } else {
                    -1L
                }
            ai == 26 ->
                if (pos + 5L <= lim) {
                    ((rawSlice.get(pos + 1L).toLong() and 0xffL) shl 24) or
                        ((rawSlice.get(pos + 2L).toLong() and 0xffL) shl 16) or
                        ((rawSlice.get(pos + 3L).toLong() and 0xffL) shl 8) or
                        (rawSlice.get(pos + 4L).toLong() and 0xffL)
                } else {
                    -1L
                }
            else -> -1L
        }
    }
    return -1L
}
