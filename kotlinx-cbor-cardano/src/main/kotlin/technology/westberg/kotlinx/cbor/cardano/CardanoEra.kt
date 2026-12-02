package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy

/**
 * Cardano ledger eras from Byron through Dijkstra with preconfigured CBOR decoder/encoder rules
 * matching `cardano-ledger-binary`, `pallas-codec` (`amaru`), `bloxbean`, and `gouroboros` (`dingo`).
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
) {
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
    ),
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

    public companion object {
        /**
         * Maps Ouroboros ChainSync header era IDs (`0` = Byron through `7` = Dijkstra) to [CardanoEra].
         */
        @JvmStatic
        public fun fromEraId(eraId: Int): CardanoEra =
            entries.firstOrNull { it.eraId == eraId }
                ?: throw IllegalArgumentException("Unknown Cardano era ID: $eraId")

        /**
         * Maps Ouroboros HardForkCombinator block wrapper tags (`[tag, block]`) to [CardanoEra]:
         * `0` (Byron EBB) and `1` (Byron Main) map to [BYRON], and `2..8` map to [SHELLEY] through [DIJKSTRA].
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
