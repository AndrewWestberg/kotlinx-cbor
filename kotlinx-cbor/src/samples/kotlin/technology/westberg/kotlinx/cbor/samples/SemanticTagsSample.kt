package technology.westberg.kotlinx.cbor.samples

import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.CborUri
import java.net.URI
import java.time.Instant

fun main() {
    val instant = Instant.parse("2026-01-01T00:00:00Z")
    val rfc3339Bytes = CborDateTime.encodeStandardDateTimeToByteArray(instant)
    val epochBytes = CborDateTime.encodeEpochDateTimeToByteArray(instant)
    check(CborDateTime.decodeInstant(rfc3339Bytes) == instant)
    check(CborDateTime.decodeEpochInstant(epochBytes) == instant)

    val endpoint = URI.create("https://example.com/cbor")
    val uriItem = CborUri.encode(endpoint)
    val selfDescribed = CborTags.withOuterTag(uriItem, CborTag.SELF_DESCRIBED_CBOR)
    val explicitChain = CborTextString(endpoint.toString(), CborTag(CborTag.URI, CborTag(CborTag.SELF_DESCRIBED_CBOR)))
    check(selfDescribed == explicitChain)
    check(CborTags.allTags(selfDescribed) == listOf(CborTag.SELF_DESCRIBED_CBOR, CborTag.URI))
    check(CborUri.decode(CborTags.untag(selfDescribed)) == endpoint)

    val rational = CborRational(1L, 3L)
    val embedded = CborEmbedded.encode(rational.toDataItem())
    val decodedRational = CborRational.fromDataItem(CborEmbedded.decode(embedded))
    check(decodedRational == rational)
}
