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
 * Era-typed Cardano block header hierarchy spanning Byron, TPraos (Shelley..Alonzo), Praos (Babbage..Conway),
 * and Dijkstra (Praos + Leios/EB announcement).
 */
public sealed class CardanoBlockHeader {
    public abstract val era: CardanoEra
    public abstract val slotOrBoundaryIndex: Long

    /** Unsigned 64-bit view of [slotOrBoundaryIndex]. */
    @get:JvmName("getSlotOrBoundaryIndexU64")
    public val slotOrBoundaryIndexU64: ULong
        get() = slotOrBoundaryIndex.toULong()
}

/**
 * Byron main or epoch-boundary block header.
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

    override val era: CardanoEra
        get() = CardanoEra.BYRON

    override val slotOrBoundaryIndex: Long
        get() = epoch * 21_600L + relativeSlot

    /** Unsigned 64-bit view of [protocolMagic]. */
    @get:JvmName("getProtocolMagicU64")
    public val protocolMagicU64: ULong
        get() = protocolMagic.toULong()

    /** Unsigned 64-bit view of [epoch]. */
    @get:JvmName("getEpochU64")
    public val epochU64: ULong
        get() = epoch.toULong()

    /** Unsigned 64-bit view of [relativeSlot]. */
    @get:JvmName("getRelativeSlotU64")
    public val relativeSlotU64: ULong
        get() = relativeSlot.toULong()

    /** Unsigned 64-bit view of [chainDifficulty]. */
    @get:JvmName("getChainDifficultyU64")
    public val chainDifficultyU64: ULong
        get() = chainDifficulty.toULong()

    public fun prevBlockHash(): ByteArray = prevHashBytes.copyOf()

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

    override fun hashCode(): Int {
        var result = protocolMagic.hashCode()
        result = 31 * result + prevHashBytes.contentHashCode()
        result = 31 * result + epoch.hashCode()
        result = 31 * result + relativeSlot.hashCode()
        result = 31 * result + chainDifficulty.hashCode()
        result = 31 * result + isEpochBoundary.hashCode()
        return result
    }

    public companion object {
        /**
         * Decodes a Byron main header `[protocol_magic, prev_block, body_proof, [slot_id, pubkey, difficulty, sig], extra]`
         * or EBB header `[protocol_magic, prev_block, body_proof, [epoch, difficulty], extra]`.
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
 * Common header-body fields shared by TPraos (Shelley..Alonzo, 15-field tuple), Praos (Babbage..Conway, 10-field tuple),
 * and Dijkstra (12-field tuple adding `header_version_info`, `block_body_contains_leios_cert`, and `eb_references_announcement`).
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

        /** Unsigned 64-bit view of [blockNumber]. */
        @get:JvmName("getBlockNumberU64")
        public val blockNumberU64: ULong
            get() = blockNumber.toULong()

        /** Unsigned 64-bit view of [slot]. */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        /** Unsigned 64-bit view of [blockBodySize]. */
        @get:JvmName("getBlockBodySizeU64")
        public val blockBodySizeU64: ULong
            get() = blockBodySize.toULong()

        /** Unsigned 32-bit view of `self_reported_software_tag` (Dijkstra `header_version_info[1]`) or `protocolMinor`. */
        public val softwareTag: Long
            get() = protocolMinor.toLong() and 0xffffffffL

        public fun prevHash(): ByteArray? = prevHashBytes?.copyOf()

        public fun issuerVkey(): ByteArray = issuerBytes.copyOf()

        public fun vrfVkey(): ByteArray = vrfBytes.copyOf()

        public fun blockBodyHash(): ByteArray = bodyHashBytes.copyOf()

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

        public companion object {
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
                            if (prev.cborSimpleValueType != CborSimpleValueType.NULL) {
                                throw CborException("HeaderBody.prevHash simple value must be null, got $prev")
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
                        val highestMajor = requireUint32(verInfo[0], "DijkstraHeaderBody.highestSupportedMajorVersion").toInt()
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
                        val major = requireUint(protoVer[0], "PraosHeaderBody.protoMajor").toInt()
                        val minor = requireUint(protoVer[1], "PraosHeaderBody.protoMinor").toInt()
                        ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                    }
                    else -> {
                        // TPraos (Shelley..Alonzo): 15-element flat tuple
                        requireArray(arr[5], "TpraosHeaderBody.nonceVrf", minSize = 2, maxSize = 2)
                        requireArray(arr[6], "TpraosHeaderBody.leaderVrf", minSize = 2, maxSize = 2)
                        val bodySize = requireUint(arr[7], "TpraosHeaderBody.blockBodySize")
                        val bodyHash = requireBytes(arr[8], "TpraosHeaderBody.blockBodyHash", expectedSize = 32)
                        val major = requireUint(arr[13], "TpraosHeaderBody.protoMajor").toInt()
                        val minor = requireUint(arr[14], "TpraosHeaderBody.protoMinor").toInt()
                        ShelleyFamilyHeaderBody(era, blockNo, slot, prevHash, issuerVkey, vrfVkey, bodySize, bodyHash, major, minor)
                    }
                }
            }
        }
    }

/**
 * Shelley..Dijkstra block header `[header_body, body_signature]` retaining the exact [KeepRaw] slice of `header_body`
 * so callers can verify KES signatures externally.
 */
public class ShelleyFamilyBlockHeader(
    override val era: CardanoEra,
    public val headerBody: KeepRaw<ShelleyFamilyHeaderBody>,
    kesSignature: ByteArray,
) : CardanoBlockHeader() {
    private val kesSigBytes = kesSignature.copyOf()

    override val slotOrBoundaryIndex: Long
        get() = headerBody.value.slot

    public fun kesSignature(): ByteArray = kesSigBytes.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ShelleyFamilyBlockHeader) return false
        return era == other.era &&
            headerBody == other.headerBody &&
            kesSigBytes.contentEquals(other.kesSigBytes)
    }

    override fun hashCode(): Int {
        var result = era.hashCode()
        result = 31 * result + headerBody.hashCode()
        result = 31 * result + kesSigBytes.contentHashCode()
        return result
    }

    public companion object {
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
 * Ouroboros HardForkCombinator multi-era ChainSync header envelope (`[era_id, header_or_tag24]`), preserving
 * the exact [KeepRaw] wire slice of the era-specific block header so callers can compute block digests externally.
 */
public class MultiEraHeaderEnvelope(
    public val era: CardanoEra,
    public val header: KeepRaw<CardanoBlockHeader>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is MultiEraHeaderEnvelope && era == other.era && header == other.header)

    override fun hashCode(): Int = 31 * era.hashCode() + header.hashCode()

    public companion object {
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(bytes: ByteArray): MultiEraHeaderEnvelope =
            decode(bytes, CardanoEra.BYRON.decoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope = CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(bytes, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decode(buffer: LongByteBuffer): MultiEraHeaderEnvelope =
            decode(buffer, CardanoEra.BYRON.decoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): MultiEraHeaderEnvelope = CardanoStreamDecoders.decodeMultiEraHeaderEnvelope(buffer, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(bytes: ByteArray): MultiEraHeaderEnvelope =
            decodeFirst(bytes, CardanoEra.BYRON.decoderConfig)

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

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): MultiEraHeaderEnvelope =
            decodeFirst(buffer, CardanoEra.BYRON.decoderConfig)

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
            val eraTag = requireUint(outer[0], "MultiEraHeaderEnvelope.eraTag").toInt()
            if (eraTag == 0) {
                // Byron N2N ChainSync wrapped header: [0, [[variant, subtag], #6.24(header_bytes)]] or [0, #6.24(header_bytes)]
                val second = outer[1]
                val (isEbb, embeddedItem) =
                    if (second is CborArray && second.size == 2) {
                        val prefix = requireArray(second[0], "ByronHeaderPrefix", minSize = 1, maxSize = 2)
                        val variant = requireUint(prefix[0], "ByronHeaderPrefix.variant").toInt()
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

            val era = CardanoEra.fromEraId(eraTag)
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
    /** Signed 64-bit representation of the output index (use [indexU64] for full unsigned `uint64` range). */
    public val index: Long = rawIndexBits

    /** Unsigned 64-bit view of the output index (`0..2^64-1`). */
    @get:JvmName("getIndexU64")
    public val indexU64: ULong
        get() = index.toULong()

    init {
        checkHashSize(hashBytes, 32, "CardanoTxInput.txHash")
    }

    @Throws(CborException::class)
    public constructor(
        txHash: ByteArray,
        index: Long,
    ) : this(
        txHash.copyOf(),
        run {
            require(index >= 0L) { "CardanoTxInput.index must be non-negative, got $index" }
            index
        },
        true,
    )

    public fun txHash(): ByteArray = hashBytes.copyOf()

    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborByteString(LongByteBuffer.wrap(hashBytes.copyOf())),
                CborInteger(indexU64),
            ),
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxInput) return false
        return index == other.index && hashBytes.contentEquals(other.hashBytes)
    }

    override fun hashCode(): Int = 31 * hashBytes.contentHashCode() + index.hashCode()

    override fun toString(): String = "CardanoTxInput(${hashBytes.toHexString()}#$indexU64)"

    public companion object {
        @JvmSynthetic
        public operator fun invoke(
            txHash: ByteArray,
            index: ULong,
        ): CardanoTxInput = CardanoTxInput(txHash.copyOf(), index.toLong(), true)

        @JvmSynthetic
        internal fun trusted(
            ownedTxHash: ByteArray,
            rawIndexBits: Long,
        ): CardanoTxInput = CardanoTxInput(ownedTxHash, rawIndexBits, true)

        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): CardanoTxInput {
            val arr = requireArray(item, "CardanoTxInput", minSize = 2, maxSize = 2)
            val txHash = requireBytes(arr[0], "CardanoTxInput.txHash", expectedSize = 32)
            val ix = requireUintULong(arr[1], "CardanoTxInput.index")
            return CardanoTxInput(txHash, ix.toLong(), true)
        }
    }
}

/**
 * Babbage/Conway `datum_option = [0, $hash32 // 1, #6.24(bytes .cbor plutus_data)]`.
 */
public sealed class DatumOption {
    public class Hash private constructor(
        private val hashBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : DatumOption() {
        @Throws(CborException::class)
        public constructor(hash: ByteArray) : this(hash.copyOf(), true)

        init {
            checkHashSize(hashBytes, 32, "DatumOption.Hash")
        }

        public fun hash(): ByteArray = hashBytes.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Hash && hashBytes.contentEquals(other.hashBytes))

        override fun hashCode(): Int = hashBytes.contentHashCode()

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedHash: ByteArray): Hash = Hash(ownedHash, true)
        }
    }

    public class Inline(public val data: KeepRaw<PlutusData>) : DatumOption() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Inline && data == other.data)

        override fun hashCode(): Int = data.hashCode()
    }

    public companion object {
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
 * Cardano transaction output supporting both legacy Shelley..Alonzo array outputs
 * `[address, amount, datum_hash?]` and Babbage..Dijkstra map outputs `{0: address, 1: amount, 2?: datum_option, 3?: script_ref}`,
 * retaining `multiasset` CBOR maps and raw map entries without loss.
 */
public class CardanoTxOutput private constructor(
    private val addressBytes: ByteArray,
    public val lovelace: Long,
    public val datumOption: DatumOption?,
    public val scriptRef: KeepRaw<CborDataItem>?,
    public val multiAsset: CborMap?,
    /** All integer-keyed CBOR map entries when decoded from a post-Alonzo map output (empty for legacy array outputs). */
    public val rawFields: Map<Long, CborDataItem>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    @JvmOverloads
    public constructor(
        address: ByteArray,
        lovelace: Long,
        datumOption: DatumOption? = null,
        scriptRef: KeepRaw<CborDataItem>? = null,
        multiAsset: CborMap? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        addressBytes = address.copyOf(),
        lovelace = lovelace,
        datumOption = datumOption,
        scriptRef = scriptRef,
        multiAsset = multiAsset,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [lovelace] (`0..2^64-1`). */
    @get:JvmName("getLovelaceU64")
    public val lovelaceU64: ULong
        get() = lovelace.toULong()

    public fun address(): ByteArray = addressBytes.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxOutput) return false
        return lovelace == other.lovelace &&
            addressBytes.contentEquals(other.addressBytes) &&
            datumOption == other.datumOption &&
            scriptRef == other.scriptRef &&
            multiAsset == other.multiAsset &&
            rawFields == other.rawFields
    }

    override fun hashCode(): Int {
        var result = addressBytes.contentHashCode()
        result = 31 * result + lovelace.hashCode()
        result = 31 * result + (datumOption?.hashCode() ?: 0)
        result = 31 * result + (scriptRef?.hashCode() ?: 0)
        result = 31 * result + (multiAsset?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

    override fun toString(): String =
        "CardanoTxOutput(address=${addressBytes.toHexString()}, lovelace=$lovelaceU64, hasMultiAsset=${multiAsset != null})"

    public companion object {
        @JvmSynthetic
        internal fun trusted(
            address: ByteArray,
            lovelace: Long,
            datumOption: DatumOption?,
            scriptRef: KeepRaw<CborDataItem>?,
            multiAsset: CborMap?,
            rawFields: Map<Long, CborDataItem>,
        ): CardanoTxOutput =
            CardanoTxOutput(
                addressBytes = address,
                lovelace = lovelace,
                datumOption = datumOption,
                scriptRef = scriptRef,
                multiAsset = multiAsset,
                rawFields = rawFields,
                trustedMarker = true,
            )

        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra,
        ): CardanoTxOutput = CardanoStreamDecoders.decodeTxOutputFromItemDetached(item, era, era.readerDecoderConfig)
    }
}

/**
 * Era-aware Shelley..Dijkstra transaction body (`transaction_body` CDDL map) and Byron transaction helper.
 *
 * All integer-keyed entries from the wire `transaction_body` map (including unmodeled CDDL fields such as
 * certificates `4`, withdrawals `5`, updates `6`, auxiliary data hash `7`, mint `9`, network ID `15`,
 * collateral return `16`, total collateral `17`, voting procedures `19`, and proposal procedures `20`)
 * are preserved in [rawFields].
 */
public class CardanoTxBody private constructor(
    public val era: CardanoEra,
    public val inputs: CborSet<CardanoTxInput>,
    public val outputs: List<CardanoTxOutput>,
    public val fee: Long,
    public val ttl: Long?,
    public val validityIntervalStart: Long?,
    private val scriptDataHashBytes: ByteArray?,
    public val collateralInputs: CborSet<CardanoTxInput>?,
    public val requiredSigners: CborSet<String>?,
    public val referenceInputs: CborSet<CardanoTxInput>?,
    public val currentTreasuryValue: Long?,
    public val treasuryDonation: Long?,
    public val governanceThreshold: UnitInterval?,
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
    @JvmOverloads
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
        fee = fee,
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHashBytes = scriptDataHash?.copyOf(),
        collateralInputs = collateralInputs,
        requiredSigners = requiredSigners,
        referenceInputs = referenceInputs,
        currentTreasuryValue = currentTreasuryValue,
        treasuryDonation = treasuryDonation,
        governanceThreshold = governanceThreshold,
        guards = guards,
        subTransactions = subTransactions,
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = directDeposits,
        accountBalanceIntervals = accountBalanceIntervals,
        startingAccountBalanceIntervals = startingAccountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [fee] (`0..2^64-1`). */
    @get:JvmName("getFeeU64")
    public val feeU64: ULong
        get() = fee.toULong()

    /** Unsigned 64-bit view of [ttl] (`0..2^64-1`). */
    @get:JvmName("getTtlU64")
    public val ttlU64: ULong?
        get() = ttl?.toULong()

    /** Unsigned 64-bit view of [validityIntervalStart] (`0..2^64-1`). */
    @get:JvmName("getValidityIntervalStartU64")
    public val validityIntervalStartU64: ULong?
        get() = validityIntervalStart?.toULong()

    /** Unsigned 64-bit view of [currentTreasuryValue] (`0..2^64-1`). */
    @get:JvmName("getCurrentTreasuryValueU64")
    public val currentTreasuryValueU64: ULong?
        get() = currentTreasuryValue?.toULong()

    /** Unsigned 64-bit view of [treasuryDonation] (`1..2^64-1`). */
    @get:JvmName("getTreasuryDonationU64")
    public val treasuryDonationU64: ULong?
        get() = treasuryDonation?.toULong()

    public fun scriptDataHash(): ByteArray? = scriptDataHashBytes?.copyOf()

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
            guards == other.guards &&
            subTransactions == other.subTransactions &&
            requiredTopLevelGuards == other.requiredTopLevelGuards &&
            directDeposits == other.directDeposits &&
            accountBalanceIntervals == other.accountBalanceIntervals &&
            startingAccountBalanceIntervals == other.startingAccountBalanceIntervals &&
            rawFields == other.rawFields
    }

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
        result = 31 * result + (guards?.hashCode() ?: 0)
        result = 31 * result + (subTransactions?.hashCode() ?: 0)
        result = 31 * result + (requiredTopLevelGuards?.hashCode() ?: 0)
        result = 31 * result + (directDeposits?.hashCode() ?: 0)
        result = 31 * result + (accountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + (startingAccountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

    public companion object {
        @get:JvmSynthetic
        internal val DIJKSTRA_ONLY_KEYS = setOf(23L, 24L, 25L, 26L, 27L)

        @JvmSynthetic
        internal fun trusted(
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
         * Decodes a Shelley..Dijkstra map-based transaction body or Byron `[inputs, outputs, attributes]` tx body
         * while retaining the exact wire slice in [KeepRaw] so callers can compute external transaction IDs.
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

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> = CardanoStreamDecoders.decodeTxBodyKeepRaw(bytes, config, era, maxMessageBytes)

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

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.CONWAY,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoTxBody> = CardanoStreamDecoders.decodeTxBodyKeepRaw(buffer, config, era, maxMessageBytes)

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
                            val pair = requireArray(inEntry, "ByronTxIn", minSize = 2, maxSize = 2)
                            val ptr = KeepRaw.decodeEmbeddedTag24(pair[1], CardanoEra.BYRON) { CardanoTxInput.fromDataItem(it) }
                            ptr.value
                        },
                        nonEmpty = true,
                        rejectDuplicates = false,
                    )
                val rawOut = requireArray(arr[1], "ByronTxBody.outputs")
                val outputs =
                    rawOut.map { outEntry ->
                        val outArr = requireArray(outEntry, "ByronTxOut", minSize = 2, maxSize = 2)
                        val addrBytes = Cbor.rawBytesOrNull(outArr[0]) ?: Cbor.encodeToByteArray(outArr[0])
                        val coin = requireUint(outArr[1], "ByronTxOut.coin")
                        CardanoTxOutput(addrBytes, coin)
                    }
                return CardanoTxBody(era = CardanoEra.BYRON, inputs = inputs, outputs = outputs, fee = 0L)
            }

            val map =
                item as? CborMap
                    ?: throw CborException("$era transaction_body must be a CBOR map, got ${item.majorType}")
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
            val fee = requireUint(feeItem, "$era transaction_body.fee")
            val ttl = map[CborInteger(3)]?.let { requireUint(it, "transaction_body.ttl") }
            val validityStart = map[CborInteger(8)]?.let { requireUint(it, "transaction_body.validity_interval_start") }
            val scriptDataHash = map[CborInteger(11)]?.let { requireBytes(it, "transaction_body.script_data_hash", 32) }
            val collateral =
                map[CborInteger(13)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = enforceNonEmptySets) { elem -> CardanoTxInput.fromDataItem(elem) }
                }

            val (guards, signers) =
                map[CborInteger(14)]?.let { rawField14 ->
                    CardanoStreamDecoders.decodeField14SignersOrGuards(rawField14, era)
                } ?: (null to null)

            val refInputs =
                map[CborInteger(18)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = enforceNonEmptySets) { elem -> CardanoTxInput.fromDataItem(elem) }
                }
            val currentTreasury = map[CborInteger(21)]?.let { requireUint(it, "transaction_body.current_treasury_value") }
            val treasuryDonation =
                map[CborInteger(22)]?.let {
                    requirePositiveCoinBigInt(it, "transaction_body.treasury_donation").toLong()
                }
            // Optional Conway/Dijkstra governance proposal parameter threshold under key 20 if present
            val govThreshold =
                (map[CborInteger(20)] as? CborArray)
                    ?.firstOrNull()
                    ?.let { proposal -> (proposal as? CborArray)?.getOrNull(2) }
                    ?.takeIf { it.tag?.ulongValue == CborTag.RATIONAL.toULong() }
                    ?.let { UnitInterval.fromDataItem(it, era) }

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
                rawFields = extractRawFields(map),
            )
        }
    }
}

/**
 * Decoded read-only Cardano transaction spanning Shelley..Dijkstra eras.
 *
 * Retains exact [KeepRaw] wire slices for [body] and [auxiliaryData] so callers can compute external
 * transaction IDs or auxiliary data digests without built-in cryptographic hashing.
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

        override fun hashCode(): Int {
            var result = era.hashCode()
            result = 31 * result + body.hashCode()
            result = 31 * result + witnessSet.hashCode()
            result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
            result = 31 * result + isValid.hashCode()
            return result
        }

        override fun toString(): String =
            "CardanoTransaction(era=$era, inputs=${body.value.inputs.size}, outputs=${body.value.outputs.size}, isValid=$isValid)"

        public companion object {
            @JvmStatic
            @Throws(CborException::class)
            public fun decode(bytes: ByteArray): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, era)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(bytes, era, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, era)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decode(buffer, era, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(bytes: ByteArray): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, era)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(bytes, era, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, era)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): KeepRaw<CardanoTransaction> = CardanoTransactionReader.decodeFirst(buffer, era, config)

            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): CardanoTransaction = CardanoTransactionReader.fromDataItem(item)

            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra,
            ): CardanoTransaction = CardanoTransactionReader.fromDataItem(item, era)
        }
    }

/**
 * Read-only multi-era Cardano transaction and block-transaction reader supporting:
 * - Shelley..Mary 3-element transactions `[transaction_body, transaction_witness_set, auxiliary_data / nil]`
 * - Alonzo..Conway 4-element transactions `[transaction_body, transaction_witness_set, is_valid : bool, auxiliary_data / nil]`
 *   and 3-element transactions `[transaction_body, transaction_witness_set, auxiliary_data / nil]`
 * - Dijkstra 4-element `block_transaction` (`[transaction_body, transaction_witness_set, auxiliary_data / nil, is_valid : bool]`)
 *   and 3- or 4-element `mempool_transaction` (`[body, wits, aux/nil]` or `[body, wits, true, aux/nil]`)
 * - HardForkCombinator `[hfc_tag, tx]` and `[hfc_tag, block]` envelopes (`hfc_tag` in `2..8` via [CardanoEra.fromHfcBlockTag]).
 *
 * Retains exact [KeepRaw] wire slices on [CardanoTransaction.body] and [CardanoTransaction.auxiliaryData] so callers
 * can compute external digests (such as `Blake2b-256` transaction IDs) outside `kotlinx-cbor`.
 */
public object CardanoTransactionReader {
    /**
     * Decodes a standalone transaction (or HFC-wrapped `[hfc_tag, tx]` envelope), auto-detecting HFC era tags
     * or Dijkstra layout features and defaulting to [CardanoEra.CONWAY] otherwise.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(bytes: ByteArray): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = config)

    /**
     * Decodes a standalone transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) under [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = null)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = null)

    @JvmStatic
    @Throws(CborException::class)
    public fun decode(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(bytes: ByteArray): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(bytes, explicitConfig = config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(bytes, era, explicitConfig = config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionAuto(buffer, explicitConfig = config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirst(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeTransactionForEra(buffer, era, explicitConfig = config, requireFullInput = false)

    /**
     * Decodes a standalone [CborDataItem] transaction (or HFC-wrapped `[hfc_tag, tx]` envelope).
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromDataItem(item: CborDataItem): CardanoTransaction {
        if (item is CborArray && item.size == 2 && item[0] is CborInteger) {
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
     * Decodes a standalone [CborDataItem] transaction (or matching HFC-wrapped `[hfc_tag, tx]` envelope) under [era] rules.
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
        if (item is CborArray && item.size == 2 && item[0] is CborInteger) {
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
     * Decodes a mempool transaction under [era] rules (for [CardanoEra.DIJKSTRA], strictly enforces
     * `mempool_transaction` layout `[body, wits, aux/nil]` or `[body, wits, true, aux/nil]`).
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, CardanoEra.DIJKSTRA, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era, explicitConfig = config)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> = CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, CardanoEra.DIJKSTRA, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeMempool(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era, explicitConfig = config)

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        bytes: ByteArray,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(bytes, era, explicitConfig = null, requireFullInput = false)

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

    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeFirstMempool(
        buffer: LongByteBuffer,
        era: CardanoEra = CardanoEra.DIJKSTRA,
    ): KeepRaw<CardanoTransaction> =
        CardanoStreamDecoders.decodeMempoolTransactionForEra(buffer, era, explicitConfig = null, requireFullInput = false)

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
     * Decodes a mempool transaction [CborDataItem] under [era] rules.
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
     * Decodes all transactions from a Shelley..Dijkstra block or HFC-wrapped `[hfc_tag, block]` envelope,
     * selecting the era-appropriate [technology.westberg.kotlinx.cbor.CborDecoderConfig] before parsing the block.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(bytes: ByteArray): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = null)

    /**
     * Decodes all transactions from a Shelley..Dijkstra block or HFC-wrapped `[hfc_tag, block]` envelope
     * using an explicit [config].
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = config)

    /**
     * Decodes all transactions from a Shelley..Dijkstra block (or matching HFC-wrapped `[hfc_tag, block]` envelope)
     * under [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, era.readerDecoderConfig)

    /**
     * Decodes all transactions from a Shelley..Dijkstra block (or matching HFC-wrapped `[hfc_tag, block]` envelope)
     * under [era] rules and custom [config].
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(buffer: LongByteBuffer): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = null)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, era.readerDecoderConfig)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> = CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, config)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(bytes: ByteArray): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(bytes, explicitConfig = config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, era.readerDecoderConfig, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        bytes: ByteArray,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(bytes, era, config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(buffer: LongByteBuffer): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = null, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsAuto(buffer, explicitConfig = config, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, era.readerDecoderConfig, requireFullInput = false)

    @JvmStatic
    @Throws(CborException::class)
    public fun decodeFirstBlockTransactions(
        buffer: LongByteBuffer,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> =
        CardanoStreamDecoders.decodeBlockTransactionsForEra(buffer, era, config, requireFullInput = false)

    /**
     * Decodes all transactions from a parsed Shelley..Dijkstra block [CborDataItem] or HFC `[hfc_tag, block]` envelope.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromBlockDataItem(item: CborDataItem): List<CardanoTransaction> {
        val root =
            if (item.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                unwrapTag24IfPresent(item, CardanoEra.BYRON, CardanoEra.BYRON.readerDecoderConfig)
            } else {
                item
            }
        val arr = requireArray(root, "CardanoBlock")
        if (arr.size == 2 && arr[0] is CborInteger) {
            val tagU64 = requireUintULong(arr[0], "CardanoBlock.hfcTag")
            if (arr[1].tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                val outerEraOrNull = if (tagU64 <= 8uL) CardanoEra.fromHfcBlockTag(tagU64.toInt()) else null
                if (outerEraOrNull == null && tagU64 != 4uL) {
                    parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                }
                val probeEra = outerEraOrNull?.takeIf { it != CardanoEra.CONWAY } ?: CardanoEra.BYRON
                val inner = unwrapTag24IfPresent(arr[1], probeEra, probeEra.readerDecoderConfig)
                if (inner is CborArray && inner.size == 2 && inner[0] is CborInteger) {
                    return fromBlockDataItem(inner)
                }
                val tagEra = outerEraOrNull ?: parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                if (tagEra == CardanoEra.BYRON) {
                    throw CborException("Byron blocks are not supported by CardanoTransactionReader")
                }
                if (tagEra == CardanoEra.CONWAY && (arr[1] as? CborByteString)?.chunked == true) {
                    throw CborException("Conway embedded CBOR (#6.24) requires a definite-length byte string")
                }
                return decodeUnwrappedBlockTransactions(inner, tagEra)
            }
            val tagEra = parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
            if (tagEra == CardanoEra.BYRON) {
                throw CborException("Byron blocks are not supported by CardanoTransactionReader")
            }
            return decodeUnwrappedBlockTransactions(arr[1], tagEra)
        }
        val inferredEra =
            when (arr.size) {
                2 -> CardanoEra.DIJKSTRA
                4 -> CardanoEra.SHELLEY
                5 -> CardanoEra.CONWAY
                else -> throw CborException("Unsupported unwrapped Cardano block arity: ${arr.size}")
            }
        return decodeUnwrappedBlockTransactions(arr, inferredEra)
    }

    /**
     * Decodes all transactions from a parsed Shelley..Dijkstra block [CborDataItem] (or matching HFC `[hfc_tag, block]` envelope)
     * under [era] rules.
     */
    @JvmStatic
    @Throws(CborException::class)
    public fun fromBlockDataItem(
        item: CborDataItem,
        era: CardanoEra,
    ): List<CardanoTransaction> = fromBlockDataItem(item, era, era.readerDecoderConfig)

    private fun fromBlockDataItem(
        item: CborDataItem,
        era: CardanoEra,
        config: CborDecoderConfig,
    ): List<CardanoTransaction> {
        if (era == CardanoEra.BYRON) {
            throw CborException("Byron blocks are not supported by CardanoTransactionReader")
        }
        val root =
            if (item.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                unwrapTag24IfPresent(item, era, config)
            } else {
                item
            }
        val arr = requireArray(root, "$era Block")
        if (arr.size == 2 && arr[0] is CborInteger) {
            val tagU64 = requireUintULong(arr[0], "CardanoBlock.hfcTag")
            if (arr[1].tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                val outerEraOrNull = if (tagU64 <= 8uL) CardanoEra.fromHfcBlockTag(tagU64.toInt()) else null
                if (outerEraOrNull == null && tagU64 != 4uL) {
                    parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                }
                val probeEra = if (tagU64 == 4uL && era != CardanoEra.ALONZO) CardanoEra.BYRON else era
                val inner = unwrapTag24IfPresent(arr[1], probeEra, config)
                if (inner is CborArray && inner.size == 2 && inner[0] is CborInteger) {
                    return fromBlockDataItem(inner, era, config)
                }
                val tagEra = outerEraOrNull ?: parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
                if (tagEra != era) {
                    throw CborException("Expected $era HFC block wrapper, got $tagEra")
                }
                if (era == CardanoEra.CONWAY && (arr[1] as? CborByteString)?.chunked == true) {
                    throw CborException("Conway embedded CBOR (#6.24) requires a definite-length byte string")
                }
                return decodeUnwrappedBlockTransactions(inner, era)
            }
            val tagEra = parseHfcTagEra(arr[0], "CardanoBlock.hfcTag")
            if (tagEra != era) {
                throw CborException("Expected $era HFC block wrapper, got $tagEra")
            }
            return decodeUnwrappedBlockTransactions(arr[1], era)
        }
        return decodeUnwrappedBlockTransactions(arr, era)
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
        val auxMapItem =
            blockArr[3] as? CborMap
                ?: throw CborException("$era Block.auxiliaryDataSet expected CBOR map, got ${blockArr[3].majorType}")
        val auxByTxIndex = HashMap<Int, KeepRaw<CardanoAuxiliaryData>>(auxMapItem.size)
        for ((keyItem, auxItem) in auxMapItem) {
            val txIdxLong = requireUint(keyItem, "$era Block.auxiliaryDataSet.txIndex")
            if (txIdxLong < 0L || txIdxLong >= txBodies.size.toLong()) {
                throw CborException("$era Block.auxiliaryDataSet index $txIdxLong out of range 0..<${txBodies.size}")
            }
            val txIdx = txIdxLong.toInt()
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
                    val idxLong = requireUint(invItem, "$era Block.invalidTransactions.txIndex")
                    if (idxLong < 0L || idxLong >= txBodies.size.toLong()) {
                        throw CborException("$era Block.invalidTransactions index $idxLong out of range 0..<${txBodies.size}")
                    }
                    set.add(idxLong.toInt())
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
    ): CborDataItem = CardanoStreamDecoders.unwrapTag24SinglePass(payload, era, config)

    private fun isUntaggedBool(item: CborDataItem): Boolean =
        item is CborSimpleValue &&
            item.tag == null &&
            (item.cborSimpleValueType == CborSimpleValueType.TRUE || item.cborSimpleValueType == CborSimpleValueType.FALSE)
}

@JvmSynthetic
internal fun extractRawFields(map: CborMap): Map<Long, CborDataItem> =
    CardanoStreamDecoders.extractDetachedRawFields(map)

internal const val MAX_UINT32: Long = 0xffffffffL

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
): CborArray {
    val arr = item as? CborArray ?: throw CborException("$context expected CBOR array, got ${item.majorType}")
    if (arr.size < minSize || arr.size > maxSize) {
        throw CborException("$context expected array size in $minSize..$maxSize, got ${arr.size}")
    }
    return arr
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
