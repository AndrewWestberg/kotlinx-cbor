package technology.westberg.kotlinx.cbor.dsl.samples

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.dsl.cborEmbedded
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.dsl.cborTagged
import technology.westberg.kotlinx.cbor.dsl.encodeToByteArray
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import java.time.Instant

fun main() {
    val item =
        cborMap {
            "name" to "kotlinx-cbor"
            "version" to 2
            "created" to dateTime(Instant.parse("2026-01-01T00:00:00Z"))
            "homepage" to uri("https://github.com/AndrewWestberg/kotlinx-cbor")
            "ratio" to rational(1L, 3L)
            "payload" to hex("deadbeef")
            "tags" to
                array {
                    +"rfc8949"
                    +"streaming"
                }
        }

    val selfDescribed =
        cborTagged(CborTag.SELF_DESCRIBED_CBOR) {
            cborEmbedded { item }
        }
    check(CborTags.allTags(selfDescribed) == listOf(CborTag.SELF_DESCRIBED_CBOR, CborTag.ENCODED_CBOR))

    val bytes = item.encodeToByteArray(Cbor.CORE_DETERMINISTIC)
    val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(bytes) as CborMap
    check(decoded.getString("name") == "kotlinx-cbor" && decoded.getInt("version") == 2)
}
