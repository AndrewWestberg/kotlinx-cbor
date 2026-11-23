package kotlinx.cbor.cardano

import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.DuplicateMapKeyPolicy

/**
 * Cardano ledger eras from Byron through Dijkstra with preconfigured CBOR decoder/encoder rules
 * matching `cardano-ledger-binary`, `pallas-codec` (`amaru`), `bloxbean`, and `gouroboros` (`dingo`).
 */
enum class CardanoEra(
    val eraId: Int,
    val decoderConfig: CborDecoderConfig,
    val encoderConfig: CborEncoderConfig,
    val requireSetTag258: Boolean,
    val encodeSetTag258: Boolean,
    val rejectDuplicateSetElements: Boolean,
    val enforceStrictUnitInterval: Boolean,
    val supportsPlutus: Boolean,
    val maxPlutusVersion: Int,
) {
    BYRON(
        eraId = 0,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                allowIndefiniteLength = true,
                validateBignumTags = false,
            ),
        encoderConfig = CborEncoderConfig.DEFAULT,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
    ),
    SHELLEY(
        eraId = 1,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                allowIndefiniteLength = true,
                validateBignumTags = false,
            ),
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        encodeSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
        maxPlutusVersion = 0,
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
    ),
    CONWAY(
        eraId = 6,
        decoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                allowIndefiniteLength = true,
                validateBignumTags = true,
            ),
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = true,
        encodeSetTag258 = true,
        rejectDuplicateSetElements = true,
        enforceStrictUnitInterval = true,
        supportsPlutus = true,
        maxPlutusVersion = 3,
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
    ), ;

    companion object {
        @JvmStatic
        fun fromEraId(eraId: Int): CardanoEra =
            entries.firstOrNull { it.eraId == eraId }
                ?: throw IllegalArgumentException("Unknown Cardano era ID: $eraId")
    }
}
