package kotlinx.cbor.cardano.ledger

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.cardano.*
import kotlinx.cbor.model.*
import java.math.BigInteger

/**
 * Era-typed Cardano block header hierarchy spanning Byron, TPraos (Shelley..Alonzo), Praos (Babbage..Conway),
 * and Dijkstra (Praos + Leios/EB announcement).
 */
sealed class CardanoBlockHeader {
    abstract val era: CardanoEra
    abstract val slotOrBoundaryIndex: Long
}

/**
 * Byron main or epoch-boundary block header.
 */
class ByronBlockHeader(
    val protocolMagic: Long,
    prevBlockHash: ByteArray,
    val epoch: Long,
    val relativeSlot: Long,
    val chainDifficulty: Long,
    val isEpochBoundary: Boolean = false,
) : CardanoBlockHeader() {
    private val prevHashBytes = prevBlockHash.copyOf()

    override val era: CardanoEra
        get() = CardanoEra.BYRON

    override val slotOrBoundaryIndex: Long
        get() = epoch * 21_600L + relativeSlot

    fun prevBlockHash(): ByteArray = prevHashBytes.copyOf()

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

    companion object {
        /**
         * Decodes a Byron main header `[protocol_magic, prev_block, body_proof, [slot_id, pubkey, difficulty, sig], extra]`
         * or EBB header `[protocol_magic, prev_block, body_proof, [epoch, difficulty], extra]`.
         */
        @JvmStatic
        fun fromDataItem(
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
class ShelleyFamilyHeaderBody
    @JvmOverloads
    constructor(
        val era: CardanoEra,
        val blockNumber: Long,
        val slot: Long,
        prevHash: ByteArray?,
        issuerVkey: ByteArray,
        vrfVkey: ByteArray,
        val blockBodySize: Long,
        blockBodyHash: ByteArray,
        val protocolMajor: Int,
        val protocolMinor: Int,
        val containsLeiosCert: Boolean? = null,
        val ebReferencesAnnouncement: EbReferencesAnnouncement? = null,
    ) {
        private val prevHashBytes = prevHash?.copyOf()
        private val issuerBytes = issuerVkey.copyOf()
        private val vrfBytes = vrfVkey.copyOf()
        private val bodyHashBytes = blockBodyHash.copyOf()

        /** Unsigned 32-bit view of `self_reported_software_tag` (Dijkstra `header_version_info[1]`) or `protocolMinor`. */
        val softwareTag: Long
            get() = protocolMinor.toLong() and 0xffffffffL

        fun prevHash(): ByteArray? = prevHashBytes?.copyOf()

        fun issuerVkey(): ByteArray = issuerBytes.copyOf()

        fun vrfVkey(): ByteArray = vrfBytes.copyOf()

        fun blockBodyHash(): ByteArray = bodyHashBytes.copyOf()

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

        companion object {
            @JvmStatic
            fun fromDataItem(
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
 * Shelley..Conway block header `[header_body, body_signature]` retaining the exact [KeepRaw] slice of `header_body`
 * for KES signature verification.
 */
class ShelleyFamilyBlockHeader(
    override val era: CardanoEra,
    val headerBody: KeepRaw<ShelleyFamilyHeaderBody>,
    kesSignature: ByteArray,
) : CardanoBlockHeader() {
    private val kesSigBytes = kesSignature.copyOf()

    override val slotOrBoundaryIndex: Long
        get() = headerBody.value.slot

    fun kesSignature(): ByteArray = kesSigBytes.copyOf()

    companion object {
        @JvmStatic
        fun fromDataItem(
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
 * Ouroboros HardForkCombinator multi-era header envelope (`[era_id, header_or_tag24]`), preserving
 * the exact [KeepRaw] bytes of the era-specific block header for `Blake2b-256` block hashing.
 */
class MultiEraHeaderEnvelope(
    val era: CardanoEra,
    val header: KeepRaw<CardanoBlockHeader>,
) {
    companion object {
        @JvmStatic
        fun decode(bytes: ByteArray): MultiEraHeaderEnvelope =
            fromDataItem(Cbor.decodeFull(bytes, CardanoEra.BYRON.decoderConfig))

        @JvmStatic
        fun fromDataItem(item: CborDataItem): MultiEraHeaderEnvelope {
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
                val rawHeader =
                    if (embeddedItem.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                        KeepRaw.decodeEmbeddedTag24(embeddedItem, CardanoEra.BYRON) {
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
            val rawHeader: KeepRaw<CardanoBlockHeader> =
                if (payload.tag?.ulongValue == CborTag.ENCODED_CBOR.toULong()) {
                    KeepRaw.decodeEmbeddedTag24(payload, era) { ShelleyFamilyBlockHeader.fromDataItem(it, era) }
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
class CardanoTxInput(
    txHash: ByteArray,
    val index: Long,
) {
    private val hashBytes = txHash.copyOf()

    init {
        checkHashSize(hashBytes, 32, "CardanoTxInput.txHash")
        require(index >= 0L) { "CardanoTxInput.index must be non-negative, got $index" }
    }

    fun txHash(): ByteArray = hashBytes.copyOf()

    fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborByteString(kotlinx.cbor.buffer.LongByteBuffer.wrap(hashBytes.copyOf())),
                CborInteger(index),
            ),
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoTxInput) return false
        return index == other.index && hashBytes.contentEquals(other.hashBytes)
    }

    override fun hashCode(): Int = 31 * hashBytes.contentHashCode() + index.hashCode()

    override fun toString(): String = "CardanoTxInput(${hashBytes.toHexString()}#$index)"

    companion object {
        @JvmStatic
        fun fromDataItem(item: CborDataItem): CardanoTxInput {
            val arr = requireArray(item, "CardanoTxInput", minSize = 2, maxSize = 2)
            val txHash = requireBytes(arr[0], "CardanoTxInput.txHash", expectedSize = 32)
            val ix = requireUint(arr[1], "CardanoTxInput.index")
            return CardanoTxInput(txHash, ix)
        }
    }
}

/**
 * Babbage/Conway `datum_option = [0, $hash32 // 1, #6.24(bytes .cbor plutus_data)]`.
 */
sealed class DatumOption {
    class Hash(hash: ByteArray) : DatumOption() {
        private val hashBytes = hash.copyOf()

        init {
            checkHashSize(hashBytes, 32, "DatumOption.Hash")
        }

        fun hash(): ByteArray = hashBytes.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Hash && hashBytes.contentEquals(other.hashBytes))

        override fun hashCode(): Int = hashBytes.contentHashCode()
    }

    class Inline(val data: KeepRaw<PlutusData>) : DatumOption() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Inline && data == other.data)

        override fun hashCode(): Int = data.hashCode()
    }

    companion object {
        @JvmStatic
        fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): DatumOption {
            val arr = requireArray(item, "DatumOption", minSize = 2, maxSize = 2)
            return when (val kind = requireUint(arr[0], "DatumOption.kind").toInt()) {
                0 -> Hash(requireBytes(arr[1], "DatumOption.hash", expectedSize = 32))
                1 -> Inline(KeepRaw.decodeEmbeddedTag24(arr[1], era) { PlutusData.fromDataItem(it, era) })
                else -> throw CborException("Invalid DatumOption kind $kind (expected 0 or 1)")
            }
        }
    }
}

/**
 * Cardano transaction output supporting both legacy Shelley..Alonzo array outputs
 * `[address, amount, datum_hash?]` and Babbage..Conway map outputs `{0: address, 1: amount, 2?: datum_option, 3?: script_ref}`.
 */
class CardanoTxOutput(
    address: ByteArray,
    val lovelace: Long,
    val datumOption: DatumOption? = null,
    val scriptRef: KeepRaw<CborDataItem>? = null,
) {
    private val addressBytes = address.copyOf()

    fun address(): ByteArray = addressBytes.copyOf()

    companion object {
        @JvmStatic
        fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra,
        ): CardanoTxOutput =
            when (item) {
                is CborArray -> {
                    if (item.size !in 2..3) {
                        throw CborException("Legacy TxOutput array expects 2 or 3 elements, got ${item.size}")
                    }
                    val addr = requireBytes(item[0], "TxOutput.address")
                    val coin = extractLovelace(item[1])
                    val datum = if (item.size == 3) DatumOption.Hash(requireBytes(item[2], "TxOutput.datumHash", 32)) else null
                    CardanoTxOutput(addr, coin, datum, null)
                }
                is CborMap -> {
                    val addrItem = item[CborInteger(0)] ?: throw CborException("Post-Alonzo TxOutput missing key 0 (address)")
                    val valItem = item[CborInteger(1)] ?: throw CborException("Post-Alonzo TxOutput missing key 1 (amount)")
                    val datum = item[CborInteger(2)]?.let { DatumOption.fromDataItem(it, era) }
                    val scriptRef =
                        item[CborInteger(3)]?.let { refItem ->
                            KeepRaw.decodeEmbeddedTag24(refItem, era) { it }
                        }
                    CardanoTxOutput(requireBytes(addrItem, "TxOutput.address"), extractLovelace(valItem), datum, scriptRef)
                }
                else -> throw CborException("Expected array or map for CardanoTxOutput, got ${item.majorType}")
            }

        private fun extractLovelace(valueItem: CborDataItem): Long =
            when (valueItem) {
                is CborInteger -> requireUint(valueItem, "TxOutput.lovelace")
                is CborArray -> {
                    if (valueItem.size != 2) throw CborException("Multi-asset value expects [coin, multiasset], got ${valueItem.size}")
                    requireUint(valueItem[0], "TxOutput.lovelace")
                }
                else -> throw CborException("Invalid TxOutput value item: ${valueItem.majorType}")
            }
    }
}

/**
 * Era-aware Shelley..Dijkstra transaction body (`transaction_body` CDDL map) and Byron transaction helper.
 */
class CardanoTxBody
    @JvmOverloads
    constructor(
        val era: CardanoEra,
        val inputs: CborSet<CardanoTxInput>,
        val outputs: List<CardanoTxOutput>,
        val fee: Long,
        val ttl: Long? = null,
        val validityIntervalStart: Long? = null,
        scriptDataHash: ByteArray? = null,
        val collateralInputs: CborSet<CardanoTxInput>? = null,
        val requiredSigners: CborSet<String>? = null,
        val referenceInputs: CborSet<CardanoTxInput>? = null,
        val currentTreasuryValue: Long? = null,
        val treasuryDonation: Long? = null,
        val governanceThreshold: UnitInterval? = null,
        val guards: CborSet<CardanoCredential>? = null,
        val subTransactions: CborSet<KeepRaw<DijkstraSubTransaction>>? = null,
        val requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
        val directDeposits: Map<String, BigInteger>? = null,
        val accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        val startingAccountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
    ) {
        private val scriptDataHashBytes = scriptDataHash?.copyOf()

        fun scriptDataHash(): ByteArray? = scriptDataHashBytes?.copyOf()

        companion object {
            private val DIJKSTRA_ONLY_KEYS = setOf(23L, 24L, 25L, 26L, 27L)

            /**
             * Decodes a Shelley..Dijkstra map-based transaction body or Byron `[inputs, outputs, attributes]` tx body
             * while retaining the exact wire slice in [KeepRaw] for `Blake2b-256` TxId calculation.
             */
            @JvmStatic
            fun decodeKeepRaw(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.CONWAY,
            ): KeepRaw<CardanoTxBody> = KeepRaw.decodeFull(bytes, era) { fromDataItem(it, era) }

            @JvmStatic
            fun fromDataItem(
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
                        if (era >= CardanoEra.DIJKSTRA) {
                            decodeDijkstraGuards(rawField14, era)
                        } else {
                            val reqSigners =
                                CborSet.fromDataItem(rawField14, era, nonEmpty = era == CardanoEra.CONWAY) { elem ->
                                    requireBytes(elem, "required_signer", 28).toHexString()
                                }
                            val asCreds =
                                CborSet.of<CardanoCredential>(
                                    reqSigners.map { CardanoCredential.KeyHash(it.hexToByteArray()) },
                                    nonEmpty = false,
                                    rejectDuplicates = false,
                                )
                            asCreds to reqSigners
                        }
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

                return CardanoTxBody(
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
                )
            }
        }
    }

internal const val MAX_UINT32: Long = 0xffffffffL

internal fun isCborNull(item: CborDataItem): Boolean =
    item is CborSimpleValue && item.tag == null && item.cborSimpleValueType == CborSimpleValueType.NULL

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

internal fun requireUint(
    item: CborDataItem,
    context: String,
): Long = requireCoinBigInt(item, context).toLong()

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

internal fun checkHashSize(
    bytes: ByteArray,
    expectedSize: Int,
    context: String,
) {
    if (bytes.size != expectedSize) {
        throw CborException("$context expected $expectedSize bytes, got ${bytes.size}")
    }
}
