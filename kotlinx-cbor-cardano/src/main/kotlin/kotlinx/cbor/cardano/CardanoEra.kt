package kotlinx.cbor.cardano

import kotlinx.cbor.CborDecoderConfig
import kotlinx.cbor.CborEncoderConfig
import kotlinx.cbor.DuplicateMapKeyPolicy

/**
 * Cardano ledger eras from Byron through Conway with preconfigured CBOR decoder/encoder rules
 * matching `cardano-ledger-binary`, `pallas-codec` (`amaru`), `bloxbean`, and `gouroboros` (`dingo`).
 */
enum class CardanoEra(
    val eraId: Int,
    val decoderConfig: CborDecoderConfig,
    val encoderConfig: CborEncoderConfig,
    val requireSetTag258: Boolean,
    val rejectDuplicateSetElements: Boolean,
    val enforceStrictUnitInterval: Boolean,
    val supportsPlutus: Boolean,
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
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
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
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
    ),
    ALLEGRA(
        eraId = 2,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
    ),
    MARY(
        eraId = 3,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = false,
    ),
    ALONZO(
        eraId = 4,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = true,
    ),
    BABBAGE(
        eraId = 5,
        decoderConfig = SHELLEY.decoderConfig,
        encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        requireSetTag258 = false,
        rejectDuplicateSetElements = false,
        enforceStrictUnitInterval = false,
        supportsPlutus = true,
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
        rejectDuplicateSetElements = true,
        enforceStrictUnitInterval = true,
        supportsPlutus = true,
    ), ;

    companion object {
        @JvmStatic
        fun fromEraId(eraId: Int): CardanoEra =
            entries.firstOrNull { it.eraId == eraId }
                ?: throw IllegalArgumentException("Unknown Cardano era ID: $eraId")
    }
}
