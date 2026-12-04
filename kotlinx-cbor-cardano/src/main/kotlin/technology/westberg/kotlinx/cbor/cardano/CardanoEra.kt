package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy

/**
 * Cardano ledger eras from Byron through Dijkstra with preconfigured CBOR decoder and encoder rules
 * matching `cardano-ledger-binary`, `pallas-codec` (`amaru`), `bloxbean`, and `gouroboros` (`dingo`).
 *
 * @property eraId Ouroboros ChainSync header era identifier (`0` for [BYRON] through `7` for [DIJKSTRA]).
 * @property decoderConfig Preconfigured [CborDecoderConfig] matching this era's ledger binary decoding rules.
 * @property encoderConfig Preconfigured [CborEncoderConfig] matching this era's ledger binary encoding rules.
 * @property requireSetTag258 Whether decoding a [CborSet] in this era requires CBOR Tag `258` (`#6.258`).
 * @property encodeSetTag258 Whether encoding a [CborSet] in this era emits CBOR Tag `258` (`#6.258`) by default.
 * @property rejectDuplicateSetElements Whether decoding a [CborSet] in this era rejects duplicate elements instead of deduplicating them.
 * @property enforceStrictUnitInterval Whether [UnitInterval.of] and [UnitInterval.fromDataItem] enforce `numerator <= denominator` in this era.
 * @property supportsPlutus Whether this era supports Plutus scripts and [PlutusData].
 * @property maxPlutusVersion Highest Plutus language version supported in this era (`0` when unsupported, `1` in [ALONZO] through `4` in [DIJKSTRA]).
 * @property allowSetTag258 Whether decoding a [CborSet] in this era permits CBOR Tag `258` (`#6.258`).
 * @property requireDefiniteTag24Bytes Whether embedded CBOR Tag `24` (`#6.24`) payloads in this era require a definite-length outer byte string.
 */
public enum class CardanoEra(
    public val eraId: Int,
    public val decoderConfig: CborDecoderConfig,
    public val encoderConfig: CborEncoderConfig,
    public val requireSetTag258: Boolean,
    public val encodeSetTag258: Boolean,
    public val rejectDuplicateSetElements: Boolean,
    public val enforceStrictUnitInterval: Boolean,
    public val supportsPlutus: Boolean,
    public val maxPlutusVersion: Int,
    public val allowSetTag258: Boolean = true,
    public val requireDefiniteTag24Bytes: Boolean = false,
) {
    /**
     * Byron era (era ID `0`) with [DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST], [CborEncoderConfig.DEFAULT],
     * mandatory duplicate-free Tag `258` sets, lenient unit intervals, and no Plutus support.
     */
    BYRON(
        eraId = 0,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints.DEFAULT,
            ),
        encoderConfig = CborEncoderConfig.DEFAULT,
        requireSetTag258 = true,
        encodeSetTag258 = true,
        rejectDuplicateSetElements = true,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
        allowSetTag258 = true,
    ),

    /**
     * Shelley era (era ID `1`) with [DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST],
     * [CborEncoderConfig.LENGTH_FIRST_CANONICAL], untagged sets only, lenient unit intervals, and no Plutus support.
     */
    SHELLEY(
        eraId = 1,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints.DEFAULT,
            ),
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
        allowSetTag258 = false,
    ),

    /**
     * Allegra era (era ID `2`) sharing [SHELLEY] CBOR, set, and interval rules with no Plutus support.
     */
    ALLEGRA(
        eraId = 2,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
        allowSetTag258 = false,
    ),

    /**
     * Mary era (era ID `3`) sharing [SHELLEY] CBOR, set, and interval rules with no Plutus support.
     */
    MARY(
        eraId = 3,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
        allowSetTag258 = false,
    ),

    /**
     * Alonzo era (era ID `4`) sharing [SHELLEY] CBOR, set, and interval rules while introducing Plutus V1 support.
     */
    ALONZO(
        eraId = 4,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = true,
        maxPlutusVersion = 1,
        allowSetTag258 = false,
    ),

    /**
     * Babbage era (era ID `5`) sharing [SHELLEY] CBOR, set, and interval rules while supporting up to Plutus V2.
     */
    BABBAGE(
        eraId = 5,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = true,
        maxPlutusVersion = 2,
        allowSetTag258 = false,
    ),

    /**
     * Conway era (era ID `6`) with [DuplicateMapKeyPolicy.REJECT], [CborEncoderConfig.LENGTH_FIRST_CANONICAL],
     * duplicate-free sets permitting and emitting Tag `258` by default, strict unit intervals, and up to Plutus V3.
     */
    CONWAY(
        eraId = 6,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints.DEFAULT,
            ),
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = true,
        rejectDuplicateSetElements = true,
        enforceStrictUnitInterval = true,
        supportsPlutus = true,
        maxPlutusVersion = 3,
        allowSetTag258 = true,
        requireDefiniteTag24Bytes = true,
    ),

    /**
     * Dijkstra era (era ID `7`) sharing [CONWAY] CBOR, set, and strict interval rules while supporting up to Plutus V4.
     */
    DIJKSTRA(
        eraId = 7,
        decoderConfig = CONWAY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = true,
        rejectDuplicateSetElements = true,
        enforceStrictUnitInterval = true,
        supportsPlutus = true,
        maxPlutusVersion = 4,
        allowSetTag258 = true,
    ), ;

    /**
     * Lookup helpers mapping Ouroboros era identifiers and HardForkCombinator block tags to [CardanoEra].
     */
    public companion object {
        /**
         * Maps an Ouroboros ChainSync header era identifier to its corresponding [CardanoEra].
         *
         * Era IDs `0` through `7` map to [BYRON] through [DIJKSTRA].
         *
         * @param eraId Ouroboros ChainSync era identifier (`0` through `7`).
         * @return Matching [CardanoEra].
         * @throws IllegalArgumentException If [eraId] does not correspond to a known Cardano era.
         */
        @JvmStatic
        public fun fromEraId(eraId: Int): CardanoEra =
            entries.firstOrNull { it.eraId == eraId }
                ?: throw IllegalArgumentException("Unknown Cardano era ID: $eraId")

        /**
         * Maps an Ouroboros HardForkCombinator block wrapper tag (`[tag, block]`) to its corresponding [CardanoEra].
         *
         * Tags `0` (Byron EBB) and `1` (Byron Main) map to [BYRON], while tags `2` through `8` map to
         * [SHELLEY] through [DIJKSTRA].
         *
         * @param tag HardForkCombinator block wrapper tag (`0` through `8`).
         * @return Matching [CardanoEra].
         * @throws IllegalArgumentException If [tag] does not correspond to a known Cardano era.
         */
        @JvmStatic
        public fun fromHfcBlockTag(tag: Int): CardanoEra =
            when (tag) {
                0, 1 -> BYRON
                2 -> SHELLEY
                3 -> ALLEGRA
                4 -> MARY
                5 -> ALONZO
                6 -> BABBAGE
                7 -> CONWAY
                8 -> DIJKSTRA
                else -> throw IllegalArgumentException("Unknown Cardano HFC block tag: $tag")
            }
    }
}
