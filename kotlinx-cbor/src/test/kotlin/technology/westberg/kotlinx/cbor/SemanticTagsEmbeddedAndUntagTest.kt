package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.canonical.canonicalMapOf
import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.*

class SemanticTagsEmbeddedAndUntagTest {
    @Test
    fun `Tag 0 and Tag 1 temporal helpers round-trip Instant and OffsetDateTime and reject invalid payloads`() {
        val expectedInstant = Instant.parse("2013-03-21T20:04:00Z")
        val expectedOffsetUtc = OffsetDateTime.of(2013, 3, 21, 20, 4, 0, 0, ZoneOffset.UTC)

        // RFC 8949 Appendix A Tag 0 vector: 0("2013-03-21T20:04:00Z")
        val tag0Hex = "c074323031332d30332d32315432303a30343a30305a"
        assertEquals(tag0Hex, CborDateTime.encodeStandardDateTimeToByteArray(expectedInstant).toHexString())
        assertEquals(tag0Hex, CborDateTime.encodeStandardDateTimeToByteArray(expectedOffsetUtc).toHexString())
        assertEquals(tag0Hex, Cbor.encodeToByteArray(expectedInstant.toCborStandardDateTime()).toHexString())
        assertEquals(tag0Hex, Cbor.encodeToByteArray(expectedOffsetUtc.toCborStandardDateTime()).toHexString())

        val decodedTag0 = Cbor.decodeFull(tag0Hex.hexToByteArray())
        assertTrue(CborDateTime.isDateTime(decodedTag0))
        assertEquals(expectedInstant, decodedTag0.toInstant())
        assertEquals(expectedOffsetUtc, decodedTag0.toOffsetDateTime())
        assertEquals(expectedInstant, CborDateTime.decodeStandardInstant(tag0Hex.hexToByteArray()))
        assertEquals(expectedOffsetUtc, CborDateTime.decodeStandardOffsetDateTime(tag0Hex.hexToByteArray()))

        // Non-UTC OffsetDateTime preserves offset on Tag 0 round-trip and normalizes to same Instant
        val offsetPlus2 = OffsetDateTime.of(2013, 3, 21, 22, 4, 0, 125_000_000, ZoneOffset.ofHoursMinutes(2, 0))
        val encodedPlus2 = CborDateTime.encodeStandardDateTimeToByteArray(offsetPlus2)
        val roundTrippedPlus2 = CborDateTime.decodeOffsetDateTime(encodedPlus2)
        assertEquals(offsetPlus2, roundTrippedPlus2)
        assertEquals(ZoneOffset.ofHours(2), roundTrippedPlus2.offset)
        assertEquals(offsetPlus2.toInstant(), CborDateTime.decodeInstant(encodedPlus2))

        // >9 fractional digits (uppercase 'T'/'Z'), -00:00, ±23:59 offsets, ±18:00 bounds, leap second :60, and chunked text string
        val subNanoItem = CborTextString("2013-03-21T20:04:00.123456789999Z", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(subNanoItem))
        assertEquals(Instant.ofEpochSecond(1363896240L, 123_456_789L), subNanoItem.toInstant())
        val negZeroOffset = CborTextString("2013-03-21T20:04:00-00:00", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(expectedOffsetUtc, negZeroOffset.toOffsetDateTime())
        val offsetPlus18 = CborTextString("2013-03-21T20:04:00+18:00", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(ZoneOffset.ofHours(18), CborDateTime.decodeStandardOffsetDateTime(offsetPlus18).offset)
        val offsetMinus18 = CborTextString("2013-03-21T20:04:00-18:00", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(ZoneOffset.ofHours(-18), CborDateTime.decodeStandardOffsetDateTime(offsetMinus18).offset)
        val offsetPlus2359 = CborTextString("2013-03-21T20:04:00+23:59", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(offsetPlus2359))
        assertEquals(Instant.parse("2013-03-20T20:05:00Z"), CborDateTime.decodeStandardInstant(offsetPlus2359))
        assertEquals(Instant.parse("2013-03-20T20:05:00Z"), offsetPlus2359.toInstant())
        assertNull(CborDateTime.decodeOffsetDateTimeOrNull(offsetPlus2359))
        assertFailsWith<CborException> { CborDateTime.decodeStandardOffsetDateTime(offsetPlus2359) }
        assertFailsWith<CborException> { offsetPlus2359.toOffsetDateTime() }
        val offsetMinus2359 = CborTextString("2013-03-21T20:04:00-23:59", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(offsetMinus2359))
        assertEquals(Instant.parse("2013-03-22T20:03:00Z"), CborDateTime.decodeStandardInstant(offsetMinus2359))
        assertFailsWith<CborException> { CborDateTime.decodeStandardOffsetDateTime(offsetMinus2359) }
        val offsetPlus1801 = CborTextString("2013-03-21T20:04:00+18:01", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(Instant.parse("2013-03-21T02:03:00Z"), CborDateTime.decodeStandardInstant(offsetPlus1801))
        assertFailsWith<CborException> { CborDateTime.decodeStandardOffsetDateTime(offsetPlus1801) }
        val leapSecond = CborTextString("2016-12-31T23:59:60Z", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(OffsetDateTime.of(2016, 12, 31, 23, 59, 59, 0, ZoneOffset.UTC), leapSecond.toOffsetDateTime())
        val leapSecondPlus2359 = CborTextString("2017-01-01T23:58:60+23:59", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertEquals(Instant.parse("2016-12-31T23:59:59Z"), CborDateTime.decodeStandardInstant(leapSecondPlus2359))
        val chunkedDateText =
            CborTextString(
                tag = CborTag(CborTag.STANDARD_DATE_TIME),
                chunked = true,
                chunks = mutableListOf(CborTextString("2013-03-21T"), CborTextString("20:04:00Z")),
            )
        assertEquals(expectedInstant, chunkedDateText.toInstant())

        // RFC 8949 Appendix A Tag 1 integer vector: 1(1363896240)
        val tag1IntHex = "c11a514b67b0"
        assertEquals(tag1IntHex, CborDateTime.encodeEpochDateTimeToByteArray(expectedInstant).toHexString())
        assertEquals(tag1IntHex, Cbor.encodeToByteArray(expectedOffsetUtc.toCborEpochDateTime()).toHexString())
        val decodedTag1Int = Cbor.decodeFull(tag1IntHex.hexToByteArray())
        assertTrue(CborDateTime.isDateTime(decodedTag1Int))
        assertEquals(expectedInstant, decodedTag1Int.toInstant())
        assertEquals(expectedOffsetUtc, decodedTag1Int.toOffsetDateTime())
        assertEquals(expectedInstant, CborDateTime.decodeEpochInstant(tag1IntHex.hexToByteArray()))

        // RFC 8949 Appendix A Tag 1 float vector: 1(1363896240.5)
        val tag1FloatHex = "c1fb41d452d9ec200000"
        val expectedHalfSec = Instant.ofEpochSecond(1363896240L, 500_000_000L)
        assertEquals(tag1FloatHex, CborDateTime.encodeEpochDateTimeToByteArray(expectedHalfSec).toHexString())
        assertEquals(tag1FloatHex, Cbor.encodeToByteArray(expectedHalfSec.toCborEpochDateTime()).toHexString())
        val decodedTag1Float = Cbor.decodeFull(tag1FloatHex.hexToByteArray())
        assertEquals(expectedHalfSec, decodedTag1Float.toInstant())
        assertEquals(expectedHalfSec.atOffset(ZoneOffset.UTC), decodedTag1Float.toOffsetDateTime())

        // Negative epoch integers, fractional floats, Instant.MAX/MIN bounds, and exact binary64 nanosecond rounding
        val preEpoch = Instant.ofEpochSecond(-1L, 500_000_000L) // -0.5s
        val encodedPreEpoch = CborDateTime.encodeEpochDateTimeToByteArray(preEpoch)
        assertEquals(preEpoch, CborDateTime.decodeInstant(encodedPreEpoch))
        assertEquals(Instant.EPOCH, Cbor.decodeFull("c1f98000".hexToByteArray()).toInstant())
        val encodedMaxInstant = CborDateTime.encodeEpochDateTime(Instant.MAX)
        assertTrue(CborDateTime.isDateTime(encodedMaxInstant))
        assertEquals(
            Instant.ofEpochSecond(31_556_889_864_403_196L),
            CborDateTime.decodeEpochInstant(encodedMaxInstant),
        )
        assertEquals(Instant.MIN, CborDateTime.decodeEpochInstant(CborDateTime.encodeEpochDateTime(Instant.MIN)))
        assertEquals(
            Instant.MIN,
            CborDateTime.decodeEpochInstant(CborDateTime.encodeEpochDateTime(Instant.MIN.plusNanos(1))),
        )
        val exactBinary64Item = CborDateTime.encodeEpochDateTime(0.1234567895)
        assertTrue(CborDateTime.isDateTime(exactBinary64Item))
        assertEquals(
            Instant.parse("1970-01-01T00:00:00.123456789Z"),
            CborDateTime.decodeEpochInstant(exactBinary64Item),
        )

        // Generic decoding still accepts non-conforming 0xc000 while typed conversion throws CborException
        val nonConformingTag0 = Cbor.decodeFull("c000".hexToByteArray())
        assertEquals(CborInteger(0L, CborTag(CborTag.STANDARD_DATE_TIME)), nonConformingTag0)
        assertFalse(CborDateTime.isDateTime(nonConformingTag0))
        assertNull(nonConformingTag0.toInstantOrNull())
        assertNull(nonConformingTag0.toOffsetDateTimeOrNull())
        assertFailsWith<CborException> { nonConformingTag0.toInstant() }
        assertFailsWith<CborException> { nonConformingTag0.toOffsetDateTime() }

        runBlocking {
            val channel = CborChannel(16)
            channel.write(LongByteBuffer.wrap("c000".hexToByteArray()))
            channel.close()
            assertEquals(CborInteger(0L, CborTag(0L)), channel.read())
        }

        // Reject NaN, +Infinity, -Infinity, out-of-range numbers, wrong major types, and malformed RFC 3339 strings
        val invalidTemporalWireVectors =
            listOf(
                "c1f97e00", // Tag 1 float16 NaN
                "c1fa7fc00000", // Tag 1 float32 NaN
                "c1fb7ff8000000000000", // Tag 1 float64 NaN
                "c1f97c00", // Tag 1 +Infinity
                "c1f9fc00", // Tag 1 -Infinity
                "c1fb7e37e43c8800759c", // Tag 1 1.0e300 overflows Instant
                "c11bffffffffffffffff", // Tag 1 2^64 - 1 overflows Instant
                "c13bffffffffffffffff", // Tag 1 -2^64 overflows Instant
                "c16161", // Tag 1 wrapping text string
                "c000", // Tag 0 wrapping integer
                "74323031332d30332d32315432303a30343a30305a", // Untagged date string
                "d82074323031332d30332d32315432303a30343a30305a", // Wrong tag (32)
                "d9d9f7c11a514b67b0", // Outer tag 55799 without untag/ignoreOuterTags
            )
        for (hex in invalidTemporalWireVectors) {
            val item = Cbor.decodeFull(hex.hexToByteArray())
            assertFalse(CborDateTime.isDateTime(item), "Expected isDateTime=false for $hex")
            assertEquals(CborDateTime.decodeInstantOrNull(item) != null, CborDateTime.isDateTime(item))
            assertFailsWith<CborException>("Expected CborException for $hex") { item.toInstant() }
            assertFailsWith<CborException>("Expected CborException for $hex") { item.toOffsetDateTime() }
            assertNull(item.toInstantOrNull())
            assertNull(item.toOffsetDateTimeOrNull())
        }

        val malformedRfc3339Strings =
            listOf(
                "",
                "yesterday",
                "not-a-timestamp",
                "2013-03-21",
                "2013-03-21t20:04:00z", // lowercase 't' and 'z' violate RFC 4287 section 3.3
                "2013-03-21t20:04:00Z", // lowercase 't'
                "2013-03-21T20:04:00z", // lowercase 'z'
                "2013-03-21 20:04:00Z", // space instead of T
                "2013-03-21T20:04Z", // missing seconds
                "2013-03-21T20:04:00", // missing offset
                "2013-03-21T20:04:00.Z", // empty fraction
                "2013-03-21T20:04:00Zextra", // trailing text
                "2013-02-29T20:04:00Z", // invalid non-leap date
                "2013-13-01T00:00:00Z", // month 13
                "2013-03-21T24:00:00Z", // hour 24
                "2013-03-21T20:60:00Z", // minute 60
                "2013-03-21T12:00:60Z", // leap second outside 23:59 UTC
                "2013-03-21T20:04:00+25:00", // invalid offset hour
                "2013-03-21T20:04:00+0100", // missing colon in offset
                "+2013-03-21T20:04:00Z", // signed year
            )
        for (bad in malformedRfc3339Strings) {
            val item = CborTextString(bad, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertFalse(CborDateTime.isDateTime(item), "Expected isDateTime=false for '$bad'")
            assertEquals(CborDateTime.decodeInstantOrNull(item) != null, CborDateTime.isDateTime(item))
            assertFailsWith<CborException>("Expected CborException for '$bad'") { item.toInstant() }
            assertFailsWith<CborException>("Expected CborException for '$bad'") { item.toOffsetDateTime() }
        }

        assertFailsWith<CborException> { CborDateTime.encodeEpochDateTime(Double.NaN) }
        assertFailsWith<CborException> { CborDateTime.encodeEpochDateTime(Double.POSITIVE_INFINITY) }
        assertFailsWith<CborException> { CborDateTime.encodeEpochDateTime(Double.NEGATIVE_INFINITY) }
        assertFailsWith<CborException> { CborDateTime.encodeStandardDateTime(OffsetDateTime.of(10000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)) }
        assertFailsWith<CborException> { CborDateTime.encodeStandardDateTime(OffsetDateTime.of(-1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)) }
        assertFailsWith<CborException> {
            CborDateTime.encodeStandardDateTime(OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutesSeconds(1, 2, 3)))
        }
    }

    @Test
    fun `Tag 32 URI helpers round-trip RFC 8949 vector and reject invalid URIs or wrong major types`() {
        val uriHex = "d82076687474703a2f2f7777772e6578616d706c652e636f6d"
        val expectedUri = URI("http://www.example.com")

        assertEquals(uriHex, CborUri.encodeToByteArray(expectedUri).toHexString())
        assertEquals(uriHex, Cbor.encodeToByteArray(expectedUri.toCborUri()).toHexString())
        assertEquals(uriHex, Cbor.encodeToByteArray(CborUri.encode("http://www.example.com")).toHexString())

        val decodedItem = Cbor.decodeFull(uriHex.hexToByteArray())
        assertTrue(CborUri.isUri(decodedItem))
        assertEquals(expectedUri, decodedItem.toUri())
        assertEquals(expectedUri, CborUri.decode(uriHex.hexToByteArray()))
        assertEquals("http://www.example.com", decodedItem.toUriString())
        assertEquals("http://www.example.com", decodedItem.toUriStringOrNull())
        assertEquals("http://www.example.com", CborUri.decodeString(decodedItem))
        assertEquals("http://www.example.com", CborUri.decodeStringOrNull(decodedItem))
        assertEquals("http://www.example.com", CborUri.decodeString(uriHex.hexToByteArray()))

        // Chunked Tag 32 URI text string decodes cleanly
        val chunkedUri =
            CborTextString(
                tag = CborTag(CborTag.URI),
                chunked = true,
                chunks = mutableListOf(CborTextString("https://example.org"), CborTextString("/api/v1?x=1#top")),
            )
        assertEquals(URI("https://example.org/api/v1?x=1#top"), chunkedUri.toUri())
        assertEquals("https://example.org/api/v1?x=1#top", chunkedUri.toUriString())
        assertEquals("https://example.org/api/v1?x=1#top", chunkedUri.toUriStringOrNull())
        assertEquals("https://example.org/api/v1?x=1#top", CborUri.decodeString(chunkedUri))
        assertEquals("https://example.org/api/v1?x=1#top", CborUri.decodeString(Cbor.encodeToByteArray(chunkedUri)))

        // Chunked Tag 32 RFC 3986-only URI (IPvFuture) decodes cleanly via decodeString/toUriString
        val chunkedIpvFuture =
            CborTextString(
                tag = CborTag(CborTag.URI),
                chunked = true,
                chunks = mutableListOf(CborTextString("http://[v1.fe80::a+en1]"), CborTextString("/path")),
            )
        assertTrue(CborUri.isUri(chunkedIpvFuture))
        assertEquals("http://[v1.fe80::a+en1]/path", chunkedIpvFuture.toUriString())
        assertEquals("http://[v1.fe80::a+en1]/path", chunkedIpvFuture.toUriString(requireScheme = true))
        assertEquals("http://[v1.fe80::a+en1]/path", chunkedIpvFuture.toUriStringOrNull())
        assertEquals("http://[v1.fe80::a+en1]/path", CborUri.decodeString(Cbor.encodeToByteArray(chunkedIpvFuture)))
        assertNull(chunkedIpvFuture.toUriOrNull())
        assertFailsWith<CborException> { chunkedIpvFuture.toUri() }

        // Opaque URIs with schemes (urn:, did:, mailto:) and IPv6 literals round-trip
        for (valid in listOf(
            "urn:isbn:0451450523",
            "did:key:z6MkhaXg",
            "mailto:ops@example.com",
            "http://[::1]:8080/path",
            "http://[::ffff:192.0.2.128]/path",
        )) {
            val encoded = CborUri.encode(valid)
            assertTrue(CborUri.isUri(encoded))
            assertEquals(URI(valid), encoded.toUri())
            assertEquals(URI(valid), encoded.toUri(requireScheme = true))
            assertEquals(valid, encoded.toUriString())
            assertEquals(valid, encoded.toUriString(requireScheme = true))
            assertEquals(valid, encoded.toUriStringOrNull())
            assertEquals(valid, encoded.toUriStringOrNull(requireScheme = true))
            assertEquals(valid, CborUri.decodeString(Cbor.encodeToByteArray(encoded)))
            assertEquals(valid, CborUri.decodeString(Cbor.encodeToByteArray(encoded), requireScheme = true))
        }

        // RFC 8949 Section 3.4.5.3 / RFC 3986 URI-reference accepts relative references by default,
        // while requireScheme = true enforces the RFC 3986 URI production
        for (relativeRef in listOf("", "/relative/path", "/relative/only", "relative/path", "#frag", "?query=1", "//example.com/path", "./this:that")) {
            val encodedFromString = CborUri.encode(relativeRef)
            assertTrue(CborUri.isUri(encodedFromString), "Expected isUri=true for '$relativeRef'")
            val expectedRelUri = URI(relativeRef)
            assertEquals(expectedRelUri, encodedFromString.toUri())
            assertEquals(expectedRelUri, expectedRelUri.toCborUri().toUri())
            assertEquals(expectedRelUri, CborUri.decode(CborUri.encodeToByteArray(expectedRelUri)))
            assertEquals(relativeRef, encodedFromString.toUriString())
            assertEquals(relativeRef, encodedFromString.toUriStringOrNull())
            assertEquals(relativeRef, CborUri.decodeString(Cbor.encodeToByteArray(encodedFromString)))
            assertFailsWith<CborException>("Expected requireScheme=true encode failure for '$relativeRef'") {
                CborUri.encode(relativeRef, requireScheme = true)
            }
            assertFailsWith<CborException>("Expected requireScheme=true URI.toCborUri failure for '$relativeRef'") {
                expectedRelUri.toCborUri(requireScheme = true)
            }
            assertNull(encodedFromString.toUriOrNull(requireScheme = true))
            assertFailsWith<CborException>("Expected requireScheme=true decode failure for '$relativeRef'") {
                encodedFromString.toUri(requireScheme = true)
            }
            assertNull(encodedFromString.toUriStringOrNull(requireScheme = true))
            assertNull(CborUri.decodeStringOrNull(encodedFromString, requireScheme = true))
            assertFailsWith<CborException>("Expected requireScheme=true decodeString failure for '$relativeRef'") {
                encodedFromString.toUriString(requireScheme = true)
            }
            assertFailsWith<CborException>("Expected requireScheme=true byte decodeString failure for '$relativeRef'") {
                CborUri.decodeString(Cbor.encodeToByteArray(encodedFromString), requireScheme = true)
            }
        }

        // Empty hier-part, empty authorities, IPvFuture, and large *DIGIT ports are valid RFC 3986 strings
        // that round-trip via decodeString/toUriString, while java.net.URI (RFC 2396) rejects them
        val rfc3986WithScheme =
            listOf(
                "http:",
                "urn:",
                "http:#",
                "http://",
                "foo://",
                "http://[v1.fe80::a+en1]/path",
                "http://[V7.a:b]/",
                "http://[::1]:99999999999999999999/",
            )
        for (rfc3986Uri in rfc3986WithScheme) {
            val encoded = CborUri.encode(rfc3986Uri)
            assertEquals(CborTextString(rfc3986Uri, tag = CborTag(CborTag.URI)), CborUri.encode(rfc3986Uri, requireScheme = true))
            assertTrue(CborUri.isUri(encoded), "Expected isUri=true for '$rfc3986Uri'")
            assertEquals(rfc3986Uri, CborUri.decodeString(encoded))
            assertEquals(rfc3986Uri, CborUri.decodeString(encoded, requireScheme = true))
            assertEquals(rfc3986Uri, CborUri.decodeStringOrNull(encoded))
            assertEquals(rfc3986Uri, CborUri.decodeStringOrNull(encoded, requireScheme = true))
            assertEquals(rfc3986Uri, encoded.toUriString())
            assertEquals(rfc3986Uri, encoded.toUriString(requireScheme = true))
            assertEquals(rfc3986Uri, encoded.toUriStringOrNull())
            assertEquals(rfc3986Uri, encoded.toUriStringOrNull(requireScheme = true))
            val encodedBytes = Cbor.encodeToByteArray(encoded)
            assertEquals(rfc3986Uri, CborUri.decodeString(encodedBytes))
            assertEquals(rfc3986Uri, CborUri.decodeString(encodedBytes, requireScheme = true))
            assertNull(encoded.toUriOrNull(), "Expected java.net.URI toUriOrNull=null for '$rfc3986Uri'")
            assertFailsWith<CborException>("Expected java.net.URI toUri failure for '$rfc3986Uri'") { encoded.toUri() }
        }

        val emptyAuthRel = CborUri.encode("//")
        assertTrue(CborUri.isUri(emptyAuthRel))
        assertEquals("//", CborUri.decodeString(emptyAuthRel))
        assertEquals("//", CborUri.decodeStringOrNull(emptyAuthRel))
        assertEquals("//", emptyAuthRel.toUriString())
        assertEquals("//", emptyAuthRel.toUriStringOrNull())
        assertEquals("//", CborUri.decodeString(Cbor.encodeToByteArray(emptyAuthRel)))
        assertFailsWith<CborException> { CborUri.encode("//", requireScheme = true) }
        assertNull(emptyAuthRel.toUriStringOrNull(requireScheme = true))
        assertFailsWith<CborException> { emptyAuthRel.toUriString(requireScheme = true) }
        assertNull(emptyAuthRel.toUriOrNull())
        assertFailsWith<CborException> { emptyAuthRel.toUri() }

        // Outer tags are rejected when ignoreOuterTags = false and accepted when ignoreOuterTags = true
        val outerTaggedIpvFuture = CborUri.encode("http://[v1.fe80::a+en1]/path", enclosingTag = CborTag(CborTag.SELF_DESCRIBED_CBOR))
        val outerTaggedIpvFutureBytes = Cbor.encodeToByteArray(outerTaggedIpvFuture)
        assertFalse(CborUri.isUri(outerTaggedIpvFuture))
        assertNull(outerTaggedIpvFuture.toUriStringOrNull())
        assertNull(CborUri.decodeStringOrNull(outerTaggedIpvFuture))
        assertFailsWith<CborException> { outerTaggedIpvFuture.toUriString() }
        assertFailsWith<CborException> { CborUri.decodeString(outerTaggedIpvFutureBytes) }
        assertEquals("http://[v1.fe80::a+en1]/path", outerTaggedIpvFuture.toUriString(ignoreOuterTags = true))
        assertEquals("http://[v1.fe80::a+en1]/path", outerTaggedIpvFuture.toUriString(ignoreOuterTags = true, requireScheme = true))
        assertEquals("http://[v1.fe80::a+en1]/path", outerTaggedIpvFuture.toUriStringOrNull(ignoreOuterTags = true))
        assertEquals("http://[v1.fe80::a+en1]/path", CborUri.decodeString(outerTaggedIpvFuture, ignoreOuterTags = true))
        assertEquals("http://[v1.fe80::a+en1]/path", CborUri.decodeStringOrNull(outerTaggedIpvFuture, ignoreOuterTags = true))
        assertEquals("http://[v1.fe80::a+en1]/path", CborUri.decodeString(outerTaggedIpvFutureBytes, ignoreOuterTags = true))

        // Non-ASCII IRIs and malformed RFC 3986 strings fail with CborException across encode, isUri, and decode
        for (invalidUri in listOf(
            "https://example.com/ü",
            "https://example.com/水",
            "not a uri",
            "://missing-scheme",
            "1bad:scheme",
            "this_bad:that",
            "http://[::1",
            "http://[::1]extra",
            "http://[1:2:3:4:5:6:7:8:9]",
            "http://[::ffff:256.0.0.1]",
            "http://[::ffff:01.0.0.1]",
            "http://bad%ZZescape",
            "http://bad%2",
            "http://example.com/a[b]",
            "http://example.com/#a#b",
        )) {
            assertFailsWith<CborException>("Expected encode failure for '$invalidUri'") { CborUri.encode(invalidUri) }
            val badItem = CborTextString(invalidUri, tag = CborTag(CborTag.URI))
            assertFalse(CborUri.isUri(badItem), "Expected isUri=false for '$invalidUri'")
            assertNull(badItem.toUriOrNull())
            assertFailsWith<CborException>("Expected decode failure for '$invalidUri'") { badItem.toUri() }
            assertNull(badItem.toUriStringOrNull())
            assertNull(CborUri.decodeStringOrNull(badItem))
            assertFailsWith<CborException>("Expected decodeString failure for '$invalidUri'") { badItem.toUriString() }
            assertFailsWith<CborException>("Expected byte decodeString failure for '$invalidUri'") {
                CborUri.decodeString(Cbor.encodeToByteArray(badItem))
            }
        }
        assertFailsWith<CborException> { URI("https://example.com/ü").toCborUri() }
        assertFailsWith<CborException> { URI("https://example.com/水").toCborUri() }

        for (badHex in listOf(
            "76687474703a2f2f7777772e6578616d706c652e636f6d", // untagged
            "c076687474703a2f2f7777772e6578616d706c652e636f6d", // wrong tag 0
            "d82001", // Tag 32 wrapping integer
            "d8204401020304", // Tag 32 wrapping byte string
            "d9d9f7d82076687474703a2f2f7777772e6578616d706c652e636f6d", // enclosed by Tag 55799
        )) {
            val item = Cbor.decodeFull(badHex.hexToByteArray())
            assertFalse(CborUri.isUri(item))
            assertNull(item.toUriOrNull())
            assertFailsWith<CborException>("Expected CborException for $badHex") { item.toUri() }
            assertNull(item.toUriStringOrNull())
            assertNull(CborUri.decodeStringOrNull(item))
            assertFailsWith<CborException>("Expected decodeString CborException for $badHex") { item.toUriString() }
            assertFailsWith<CborException>("Expected byte decodeString CborException for $badHex") {
                CborUri.decodeString(badHex.hexToByteArray())
            }
        }
    }

    @Test
    fun `Tag 24 embedded CBOR helpers unwrap definite chunked and sequence payloads without IllegalArgumentException`() {
        // Definite Tag 24 vector: d81843820102 -> 24(h'820102') -> [1, 2]
        val definiteHex = "d81843820102"
        val outerDefinite = Cbor.decodeFull(definiteHex.hexToByteArray()) as CborByteString
        assertTrue(CborEmbedded.isEmbeddedCbor(outerDefinite))
        val expectedTwoArray = CborArray(mutableListOf(CborInteger(1L), CborInteger(2L)))
        assertEquals(expectedTwoArray, outerDefinite.decodeEmbeddedCbor())
        assertEquals(expectedTwoArray, Cbor.DEFAULT.decodeEmbeddedCbor(outerDefinite))
        assertEquals(expectedTwoArray, Cbor.decodeEmbeddedCbor(definiteHex.hexToByteArray(), CborDecoderConfig.DEFAULT))

        // Encoding round-trip
        val reEncoded = expectedTwoArray.encodeEmbeddedCbor()
        assertEquals(definiteHex, Cbor.encodeToByteArray(reEncoded).toHexString())
        assertEquals(definiteHex, Cbor.encodeToByteArray(Cbor.DEFAULT.encodeEmbeddedCbor(expectedTwoArray)).toHexString())

        // Chunked Tag 24 vector: d8185f428101ff -> 24((_ h'8101')) -> [1]
        val chunkedHex = "d8185f428101ff"
        val outerChunked = Cbor.decodeFull(chunkedHex.hexToByteArray()) as CborByteString
        assertTrue(outerChunked.chunked)
        assertEquals(2L, outerChunked.byteLength)
        assertContentEquals("8101".hexToByteArray(), outerChunked.toByteArray())
        assertContentEquals("8101".hexToByteArray(), outerChunked.toLongByteBuffer().toByteArray())
        val expectedSingleArray = CborArray(mutableListOf(CborInteger(1L)))
        assertEquals(expectedSingleArray, outerChunked.decodeEmbeddedCbor())
        assertEquals(expectedSingleArray, Cbor.DEFAULT.decodeEmbeddedCbor(chunkedHex.hexToByteArray()))

        // Flow-backed chunked Tag 24 byte string works without throwing IllegalArgumentException
        val flowEmbedded =
            CborByteString(
                tag = CborTag(CborTag.ENCODED_CBOR),
                chunked = true,
                chunkWriterFlow =
                    flowOf(
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(0x82.toByte()))),
                        CborByteString(LongByteBuffer.wrap(byteArrayOf(0x01, 0x02))),
                    ),
            )
        assertEquals(expectedTwoArray, flowEmbedded.decodeEmbeddedCbor())

        // Multi-item embedded CBOR sequence (both definite and chunked)
        val seqItems = listOf(CborInteger(1L), CborTextString("hi"), CborSimpleValue.TRUE)
        val encodedSeqItem = Cbor.DEFAULT.encodeEmbeddedCborSequence(seqItems)
        assertEquals(seqItems, encodedSeqItem.decodeEmbeddedCborSequence())
        assertEquals(seqItems, Cbor.DEFAULT.decodeEmbeddedCborSequence(Cbor.encodeToByteArray(encodedSeqItem)))
        // Single-item decodeEmbeddedCbor rejects multi-item trailing bytes and empty embedded bytes
        assertFailsWith<CborException> { encodedSeqItem.decodeEmbeddedCbor() }
        val emptyEmbedded = Cbor.decodeFull("d81840".hexToByteArray())
        assertEquals(emptyList(), emptyEmbedded.decodeEmbeddedCborSequence())
        assertFailsWith<CborException> { emptyEmbedded.decodeEmbeddedCbor() }

        val chunkedSeq =
            Cbor.decodeFull("d8185f41014362686941f5ff".hexToByteArray())
        assertEquals(seqItems, chunkedSeq.decodeEmbeddedCborSequence())

        // Decoder/encoder config propagation: CORE_DETERMINISTIC normalizes inner map on encode & enforces deterministic inner rules on decode
        val unsortedInnerMap =
            CborMap(
                linkedMapOf(
                    CborTextString("bb") to CborInteger(1L),
                    CborTextString("a") to CborInteger(2L),
                ),
            )
        val detEmbedded = Cbor.CORE_DETERMINISTIC.encodeEmbeddedCbor(unsortedInnerMap)
        val detDecoded = Cbor.CORE_DETERMINISTIC.decodeEmbeddedCbor(detEmbedded) as CborMap
        assertEquals(listOf(CborTextString("a"), CborTextString("bb")), detDecoded.keys.toList())

        val nonDetInnerEmbedded = CborEmbedded.encodeBytes("9f0102ff".hexToByteArray())
        assertEquals(expectedTwoArray, nonDetInnerEmbedded.decodeEmbeddedCbor(CborDecoderConfig.DEFAULT))
        assertFailsWith<CborException> { nonDetInnerEmbedded.decodeEmbeddedCbor(CborDecoderConfig.CORE_DETERMINISTIC) }

        // Wrong tag, missing tag, wrong major type, and truncated inner bytes throw CborException
        for (badEmbeddedHex in listOf("43820102", "d743820102", "d81801", "d818428201", "d9d9f7d81843820102")) {
            assertFailsWith<CborException>("Expected CborException for $badEmbeddedHex") {
                Cbor.DEFAULT.decodeEmbeddedCbor(badEmbeddedHex.hexToByteArray())
            }
            assertFailsWith<CborException>("Expected sequence CborException for $badEmbeddedHex") {
                Cbor.DEFAULT.decodeEmbeddedCborSequence(badEmbeddedHex.hexToByteArray())
            }
        }
    }

    @Test
    fun `tag inspection and untag helpers preserve wire slices and unwrap outer tags for maps and bignums`() {
        // Acceptance vector 4: d9d9f7c11a514b67b0 -> 55799(1(1363896240))
        val stackedEpoch = Cbor.decodeFull("d9d9f7c11a514b67b0".hexToByteArray())
        assertEquals(55799L, stackedEpoch.outermostTag())
        assertEquals(1L, stackedEpoch.innermostTag())
        assertEquals(listOf(55799L, 1L), stackedEpoch.allTags())
        assertTrue(stackedEpoch.hasOutermostTag(CborTag.SELF_DESCRIBED_CBOR))
        assertFalse(stackedEpoch.hasOutermostTag(CborTag.EPOCH_DATE_TIME))
        assertTrue(stackedEpoch.hasTag(CborTag.SELF_DESCRIBED_CBOR))
        assertTrue(stackedEpoch.hasTag(CborTag.EPOCH_DATE_TIME))
        assertFalse(stackedEpoch.hasTag(CborTag.STANDARD_DATE_TIME))

        val unwrappedOnce = stackedEpoch.untag()
        assertEquals(listOf(1L), unwrappedOnce.allTags())
        assertEquals("c11a514b67b0", Cbor.rawBytesOrNull(unwrappedOnce)?.toHexString())
        assertEquals(Instant.ofEpochSecond(1363896240L), unwrappedOnce.toInstant())

        val unwrappedAll = stackedEpoch.untagAll()
        assertNull(unwrappedAll.outermostTag())
        assertNull(unwrappedAll.innermostTag())
        assertEquals(emptyList(), unwrappedAll.allTags())
        assertEquals("1a514b67b0", Cbor.rawBytesOrNull(unwrappedAll)?.toHexString())

        // Acceptance vector 5a: untag() makes d9d9f7a1616101 equal to a1616101 while retaining a1616101 in Cbor.rawBytesOrNull
        val selfDescribedMap = Cbor.decodeFull("d9d9f7a1616101".hexToByteArray())
        val plainMap = Cbor.decodeFull("a1616101".hexToByteArray())
        assertNotEquals(plainMap, selfDescribedMap)
        assertTrue(selfDescribedMap.hasOutermostTag(CborTag.SELF_DESCRIBED_CBOR))
        val untaggedMap = selfDescribedMap.untag()
        assertEquals(plainMap, untaggedMap)
        assertEquals(plainMap.hashCode(), untaggedMap.hashCode())
        assertEquals("a1616101", Cbor.rawBytesOrNull(untaggedMap)?.toHexString())
        // Conditional untag(wrongTag) is a no-op returning the original item
        assertSame(selfDescribedMap, selfDescribedMap.untag(CborTag.EPOCH_DATE_TIME))
        assertEquals(plainMap, selfDescribedMap.untag(CborTag.SELF_DESCRIBED_CBOR))

        // Acceptance vector 5b: d9d9f7c249010000000000000000 -> 55799(2(h'010000000000000000')) -> 2^64
        val twoPow64 = BigInteger.ONE.shiftLeft(64)
        val selfDescribedBignum = Cbor.decodeFull("d9d9f7c249010000000000000000".hexToByteArray())
        assertFailsWith<CborException> { selfDescribedBignum.toBigInteger() }
        assertEquals(twoPow64, selfDescribedBignum.untag().toBigInteger())
        assertEquals("c249010000000000000000", Cbor.rawBytesOrNull(selfDescribedBignum.untag())?.toHexString())
        assertEquals(twoPow64, selfDescribedBignum.untagAll(CborTag.SELF_DESCRIBED_CBOR).toBigInteger())
        assertEquals("c249010000000000000000", Cbor.rawBytesOrNull(selfDescribedBignum.untagAll(CborTag.SELF_DESCRIBED_CBOR))?.toHexString())
        assertEquals(twoPow64, selfDescribedBignum.toBigInteger(ignoreOuterTags = true))

        // Doubly-wrapped 55799(55799(2(h'010000000000000000'))) with non-preferred tag width d90002 preserves inner wire slice!
        val nonCanonicalInnerTagBignum = Cbor.decodeFull("d9d9f7d9d9f7d9000249010000000000000000".hexToByteArray())
        val stripped55799 = nonCanonicalInnerTagBignum.untagAll(CborTag.SELF_DESCRIBED_CBOR)
        assertEquals(listOf(2L), stripped55799.allTags())
        assertEquals("d9000249010000000000000000", Cbor.rawBytesOrNull(stripped55799)?.toHexString())
        assertEquals(twoPow64, stripped55799.toBigInteger())

        // Non-canonical map/integer body slices remain zero-loss across untag and untagAll across all major types
        val nonCanonicalTaggedItems =
            listOf(
                "d9d9f71800" to "1800", // non-preferred integer 0
                "d9d9f7580161" to "580161", // non-preferred bstr
                "d9d9f7780161" to "780161", // non-preferred tstr
                "d9d9f79f0102ff" to "9f0102ff", // indefinite array
                "d9d9f7bf616201616102ff" to "bf616201616102ff", // indefinite non-sorted map
                "d9d9f7f820" to "f820", // simple(32)
                "d9d9f7fb3ff8000000000000" to "fb3ff8000000000000", // non-narrowed float64 1.5
            )
        for ((taggedHex, expectedBodyHex) in nonCanonicalTaggedItems) {
            val decoded = Cbor.decodeFull(taggedHex.hexToByteArray())
            assertEquals(expectedBodyHex, Cbor.rawBytesOrNull(decoded.untag())?.toHexString(), taggedHex)
            assertEquals(expectedBodyHex, Cbor.rawBytesOrNull(decoded.untagAll())?.toHexString(), taggedHex)
        }

        // Unsigned 64-bit max tag (0xffffffffffffffffuL == -1L) round-trips through Long and ULong helpers
        val maxTagItem = Cbor.decodeFull("dbffffffffffffffff01".hexToByteArray())
        assertEquals(-1L, maxTagItem.outermostTag())
        assertEquals(ULong.MAX_VALUE, maxTagItem.outermostULongTag())
        assertEquals(listOf(ULong.MAX_VALUE), maxTagItem.allULongTags())
        assertTrue(maxTagItem.hasTag(-1L))
        assertTrue(maxTagItem.hasTag(ULong.MAX_VALUE))
        assertTrue(maxTagItem.hasOutermostTag(ULong.MAX_VALUE))
        assertEquals(CborInteger(1L), maxTagItem.untag(ULong.MAX_VALUE))
    }

    @Test
    fun `20000 deep tag chains traverse inspect untag and format without stack overflow`() {
        val depth = 20_000
        // Outermost tag 55799 (d9d9f7), followed by 19,998 tags of 1 (c1), innermost tag 0 (c0), wrapping "2013-03-21T20:04:00Z"
        val deepHex = "d9d9f7" + "c1".repeat(depth - 2) + "c074323031332d30332d32315432303a30343a30305a"
        assertFailsWith<CborException> { Cbor.decodeFull(deepHex.hexToByteArray()) }
        val deepItem =
            Cbor.decodeFull(
                deepHex.hexToByteArray(),
                CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED),
            )

        assertEquals(55799L, deepItem.outermostTag())
        assertEquals(0L, deepItem.innermostTag())
        assertTrue(deepItem.hasOutermostTag(55799L))
        assertTrue(deepItem.hasTag(0L))
        assertTrue(deepItem.hasTag(1L))
        assertFalse(deepItem.hasTag(32L))

        val tags = deepItem.allTags()
        assertEquals(depth, tags.size)
        assertEquals(55799L, tags.first())
        assertEquals(1L, tags[1])
        assertEquals(0L, tags.last())

        // Iterative RFC 8949 diagnostic toString() does not overflow the stack on 20,000 tags
        assertEquals(
            "55799(" + "1(".repeat(depth - 2) + "0()" + ")".repeat(depth - 1),
            deepItem.tag!!.toString(),
        )
        assertEquals(
            "55799(" + "1(".repeat(depth - 2) + "0(\"2013-03-21T20:04:00Z\")" + ")".repeat(depth - 1),
            deepItem.toString(),
        )

        // untag() strips 55799, leaving 19,999 tags with zero-loss wire bytes
        val afterOneUntag = deepItem.untag()
        assertEquals(depth - 1, afterOneUntag.allTags().size)
        assertEquals(1L, afterOneUntag.outermostTag())
        assertEquals(0L, afterOneUntag.innermostTag())
        assertEquals(deepHex.removePrefix("d9d9f7"), Cbor.rawBytesOrNull(afterOneUntag)?.toHexString())

        // untagAll(1L) removes all 19,998 Tag 1 wrappers, leaving [55799, 0], then untag() leaves Tag 0!
        val strippedOnes = deepItem.untagAll(1L)
        assertEquals(listOf(55799L, 0L), strippedOnes.allTags())
        val onlyTag0 = strippedOnes.untag()
        assertEquals(listOf(0L), onlyTag0.allTags())
        assertEquals("c074323031332d30332d32315432303a30343a30305a", Cbor.rawBytesOrNull(onlyTag0)?.toHexString())
        assertEquals(Instant.parse("2013-03-21T20:04:00Z"), onlyTag0.toInstant())

        // untagAll() strips all 20,000 tags in O(1) body copy
        val completelyUntagged = deepItem.untagAll()
        assertEquals(emptyList(), completelyUntagged.allTags())
        assertEquals("74323031332d30332d32315432303a30343a30305a", Cbor.rawBytesOrNull(completelyUntagged)?.toHexString())
    }

    @Test
    fun `CanonicalMap sorts encoded temporal URI embedded and untagged items deterministically`() {
        val instant = Instant.parse("2013-03-21T20:04:00Z")
        val kTag0 = instant.toCborStandardDateTime()
        val kTag1 = instant.toCborEpochDateTime()
        val kUri = URI("https://example.com").toCborUri()
        val kEmbedded = CborInteger(7L).encodeEmbeddedCbor()
        val kUntagged = Cbor.decodeFull("d9d9f76161".hexToByteArray()).untag() // "a"

        val items = listOf(kTag0, kTag1, kUri, kEmbedded, kUntagged)

        val lengthFirstMap = canonicalMapOf(*items.mapIndexed { idx, k -> k to CborInteger(idx.toLong()) }.toTypedArray())
        val coreDetMap = coreDeterministicMapOf(*items.mapIndexed { idx, k -> k to CborInteger(idx.toLong()) }.toTypedArray())

        assertEquals(5, lengthFirstMap.size)
        assertEquals(5, coreDetMap.size)
        // Shortest encoded item is "a" (2 bytes: 6161), so it must be first in length-first canonical order
        assertEquals(kUntagged, (lengthFirstMap as CanonicalMap).firstKey())

        // Encoded canonical maps pass strict canonical decoders
        val lengthFirstBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(CborMap(lengthFirstMap))
        val coreDetBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(coreDetMap))
        assertEquals(5, (Cbor.LENGTH_FIRST_CANONICAL.decodeFull(lengthFirstBytes) as CborMap).size)
        assertEquals(5, (Cbor.CORE_DETERMINISTIC.decodeFull(coreDetBytes) as CborMap).size)
    }

    @Test
    fun `untag preserves RFC 8949 diagnostic indicators, reserved simple values, and streaming pipe behavior`() =
        runBlocking {
            // Non-preferred widths remain visible in diagnostic toString() across untag() / untagAll()
            val nonPreferredNested = Cbor.decodeFull("d9d9f7d900011800".hexToByteArray())
            assertEquals("55799(1_1(0_0))", nonPreferredNested.toString())
            assertEquals("1_1(0_0)", nonPreferredNested.untag().toString())
            assertEquals("0_0", nonPreferredNested.untagAll().toString())
            assertEquals("0", nonPreferredNested.untagAll().toDiagnosticString(includeEncodingIndicators = false))

            // Reserved simple value survives untag() without throwing and renders diagnostic notation
            val taggedReserved = CborSimpleValue(CborSimpleValueType.RESERVED, tag = CborTag(CborTag.SELF_DESCRIBED_CBOR))
            assertEquals("55799(simple(24))", taggedReserved.toString())
            val untaggedReserved = taggedReserved.untag()
            assertEquals(CborSimpleValue.RESERVED, untaggedReserved)
            assertEquals("simple(24)", untaggedReserved.toString())

            // Streaming round-trip through CborBytePipe + CborGenerator + CborParser
            val instant = Instant.parse("2013-03-21T20:04:00Z")
            val uri = URI("https://example.org/stream")
            val payload = CborArray(mutableListOf(CborInteger(1L), CborTextString("ok")))
            val embedded = payload.encodeEmbeddedCbor(enclosingTag = CborTag(CborTag.SELF_DESCRIBED_CBOR))

            val flowBytes =
                CborByteString(
                    tag = CborTag(CborTag.SELF_DESCRIBED_CBOR),
                    chunked = true,
                    chunkWriterFlow =
                        flowOf(
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(0x0a))),
                            CborByteString(LongByteBuffer.wrap(byteArrayOf(0x0b, 0x0c))),
                        ),
                )
            val untaggedFlowBytes = flowBytes.untag() as CborByteString
            assertNotNull(untaggedFlowBytes.streamingFlowOrNull())

            val pipe = CborBytePipe(1024L)
            CborGenerator(pipe, CborEncoderConfig.DEFAULT, 64, closePipeOnClose = true).use { gen ->
                gen.writeDataItem(instant.toCborStandardDateTime())
                gen.writeDataItem(instant.toCborEpochDateTime())
                gen.writeDataItem(uri.toCborUri())
                gen.writeDataItem(embedded)
                gen.writeDataItem(nonPreferredNested.untag())
                gen.writeDataItem(untaggedFlowBytes)
                gen.flush()
            }

            val parser = CborParser(pipe, CborDecoderConfig.DEFAULT)
            assertEquals(instant, parser.readDataItem().toInstant())
            assertEquals(instant, parser.readDataItem().toInstant())
            assertEquals(uri, parser.readDataItem().toUri())
            val parsedEmbedded = parser.readDataItem()
            assertTrue(parsedEmbedded.hasOutermostTag(CborTag.SELF_DESCRIBED_CBOR))
            assertEquals(payload, parsedEmbedded.untag().decodeEmbeddedCbor())
            val parsedNonPreferred = parser.readDataItem()
            assertEquals("1_1(0_0)", parsedNonPreferred.toString())
            assertEquals("d900011800", Cbor.rawBytesOrNull(parsedNonPreferred)?.toHexString())
            val parsedFlowBytes = parser.readDataItem() as CborByteString
            assertTrue(parsedFlowBytes.chunked)
            assertContentEquals(byteArrayOf(0x0a, 0x0b, 0x0c), parsedFlowBytes.toByteArray())
            assertNull(parser.readDataItemOrNull())
        }

    @Test
    fun `toByteArray and CborTag Long constructors preserve positions and unsigned 64-bit tags`() =
        runBlocking {
            val empty = LongByteBuffer.allocate(0)
            assertContentEquals(byteArrayOf(), empty.toByteArray())

            val buffer = LongByteBuffer.allocate(5)
            buffer.put(10).put(20).put(30).put(40).flip()
            assertEquals(10.toByte(), buffer.get())
            assertEquals(1L, buffer.position)
            val sliceBytes = buffer.toByteArray()
            assertContentEquals(byteArrayOf(20, 30, 40), sliceBytes)
            assertEquals(1L, buffer.position)
            assertEquals(4L, buffer.limit)
            sliceBytes[0] = 99
            assertEquals(20.toByte(), buffer.get())

            val simpleTag = CborTag(42L)
            assertEquals(CborTag(42uL), simpleTag)
            val nestedTag = CborTag(43L, simpleTag)
            assertEquals(CborTag(43uL, CborTag(42uL)), nestedTag)
            val maxUnsignedTag = CborTag(-1L)
            assertEquals(ULong.MAX_VALUE, maxUnsignedTag.ulongValue)
            assertEquals(CborTag(ULong.MAX_VALUE), maxUnsignedTag)
            assertContentEquals(
                "dbffffffffffffffff00".hexToByteArray(),
                CborInteger(0L, maxUnsignedTag).encodeCbor().toByteArray()
            )
            assertNotEquals(CborTag(1L), CborTag(2L))
        }

    @Test
    fun `CborTag DECIMAL_FRACTION and BIGFLOAT constants inspect round-trip and canonicalize RFC 8949 section 3_4_4 payloads`(): Unit =
        runBlocking {
            assertEquals(4L, CborTag.DECIMAL_FRACTION)
            assertEquals(5L, CborTag.BIGFLOAT)
            assertEquals(CborTag(4L), CborTag(CborTag.DECIMAL_FRACTION))
            assertEquals(CborTag(5L), CborTag(CborTag.BIGFLOAT))
            assertSame(Cbor.decodeFull("c400".hexToByteArray()).tag, Cbor.decodeFull("c401".hexToByteArray()).tag)
            assertSame(Cbor.decodeFull("c500".hexToByteArray()).tag, Cbor.decodeFull("c501".hexToByteArray()).tag)

            // RFC 8949 Appendix A / §3.4.4 vectors: 273.15 = 4([-2, 27315]) -> c48221196ab3, 1.5 = 5([-1, 3]) -> c5822003
            val decFractionHex = "c48221196ab3"
            val bigfloatHex = "c5822003"

            val decItem = decodeAcrossBufferAndStreaming(decFractionHex.hexToByteArray(), CborDecoderConfig.CORE_DETERMINISTIC)
            assertTrue(decItem.hasOutermostTag(CborTag.DECIMAL_FRACTION))
            assertTrue(CborTag.hasTag(decItem, CborTag.DECIMAL_FRACTION))
            assertEquals(CborTag.DECIMAL_FRACTION, CborTag.outermostTag(decItem))
            assertEquals("4([-2, 27315])", decItem.toDiagnosticNotation())
            assertEquals(decItem, Cbor.parseDiagnostic("4([-2, 27315])"))
            assertEquals(
                CborArray(mutableListOf(CborInteger(-2L), CborInteger(27315L))),
                decItem.untag(CborTag.DECIMAL_FRACTION),
            )

            val bigfloatItem = decodeAcrossBufferAndStreaming(bigfloatHex.hexToByteArray(), CborDecoderConfig.CORE_DETERMINISTIC)
            assertTrue(bigfloatItem.hasOutermostTag(CborTag.BIGFLOAT))
            assertTrue(CborTag.hasTag(bigfloatItem, CborTag.BIGFLOAT))
            assertEquals(CborTag.BIGFLOAT, CborTag.outermostTag(bigfloatItem))
            assertEquals("5([-1, 3])", bigfloatItem.toDiagnosticNotation())
            assertEquals(bigfloatItem, Cbor.parseDiagnostic("5([-1, 3])"))
            assertEquals(
                CborArray(mutableListOf(CborInteger(-1L), CborInteger(3L))),
                bigfloatItem.untag(CborTag.BIGFLOAT),
            )

            // Tag 4 and Tag 5 with Tag 2 / Tag 3 bignum mantissas (RFC 8949 §3.4.4)
            val twoPow64 = BigInteger.ONE.shiftLeft(64)
            val negBigMantissa = twoPow64.negate().subtract(BigInteger.ONE)
            val decWithBignum =
                CborArray(
                    mutableListOf<CborDataItem>(CborInteger(-18L), CborBignum.encode(twoPow64)),
                    tag = CborTag(CborTag.DECIMAL_FRACTION),
                )
            val bigfloatWithNegBignum =
                CborArray(
                    mutableListOf<CborDataItem>(CborInteger(-64L), CborBignum.encode(negBigMantissa)),
                    tag = CborTag(CborTag.BIGFLOAT),
                )
            val decBignumWire = Cbor.CORE_DETERMINISTIC.encodeToByteArray(decWithBignum)
            val bigfloatBignumWire = Cbor.CORE_DETERMINISTIC.encodeToByteArray(bigfloatWithNegBignum)
            assertEquals("c48231c249010000000000000000", decBignumWire.toHexString())
            assertEquals("c582383fc349010000000000000000", bigfloatBignumWire.toHexString())
            val decodedDecBignum = decodeAcrossBufferAndStreaming(decBignumWire, CborDecoderConfig.CORE_DETERMINISTIC) as CborArray
            val decodedBigfloatBignum =
                decodeAcrossBufferAndStreaming(bigfloatBignumWire, CborDecoderConfig.CORE_DETERMINISTIC) as CborArray
            assertEquals(twoPow64, decodedDecBignum[1].toBigInteger())
            assertEquals(negBigMantissa, decodedBigfloatBignum[1].toBigInteger())

            // Non-minimal Tag 2 bignum mantissa inside Tag 4 / Tag 5 demotes to basic integer under canonical encoders
            val nonMinimalDec = Cbor.decodeFull("c48221c2426ab3".hexToByteArray())
            val nonMinimalBigfloat = Cbor.decodeFull("c58220c24103".hexToByteArray())
            assertEquals(decFractionHex, Cbor.CORE_DETERMINISTIC.encodeToByteArray(nonMinimalDec).toHexString())
            assertEquals(decFractionHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(nonMinimalDec).toHexString())
            assertEquals(bigfloatHex, Cbor.CORE_DETERMINISTIC.encodeToByteArray(nonMinimalBigfloat).toHexString())
            assertEquals(bigfloatHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(nonMinimalBigfloat).toHexString())
        }

    @Test
    fun `Tag 0 and Tag 1 enforce century leap years 30-day rollovers fractional leap seconds and bignum rejection`() {
        // 1. Gregorian century leap-year rule: 2000-02-29 and 2024-02-29 are leap days; 1900-02-29 and 2100-02-29 are not
        for (validLeap in listOf("2000-02-29T00:00:00Z", "2000-02-29T23:59:59Z", "2024-02-29T12:34:56Z")) {
            val item = CborTextString(validLeap, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertTrue(CborDateTime.isDateTime(item), "Expected valid leap day for $validLeap")
            assertEquals(Instant.parse(validLeap), item.toInstant())
            assertEquals(OffsetDateTime.parse(validLeap), item.toOffsetDateTime())
        }
        for (invalidLeap in listOf("1900-02-29T00:00:00Z", "2100-02-29T12:00:00Z", "2021-02-29T00:00:00Z")) {
            val item = CborTextString(invalidLeap, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertFalse(CborDateTime.isDateTime(item), "Expected non-leap rejection for $invalidLeap")
            assertNull(item.toInstantOrNull())
            assertNull(item.toOffsetDateTimeOrNull())
            assertFailsWith<CborException> { item.toInstant() }
            assertFailsWith<CborException> { item.toOffsetDateTime() }
        }

        // 2. 30-day month rollovers (April, June, September, November) and day/month bounds
        for (validEndOfMonth in listOf(
            "2021-04-30T23:59:59Z",
            "2021-06-30T23:59:59Z",
            "2021-09-30T23:59:59Z",
            "2021-11-30T23:59:59Z",
        )) {
            val item = CborTextString(validEndOfMonth, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertTrue(CborDateTime.isDateTime(item))
            assertEquals(Instant.parse(validEndOfMonth), item.toInstant())
        }
        for (rolledOverDate in listOf(
            "2021-04-31T00:00:00Z",
            "2021-06-31T00:00:00Z",
            "2021-09-31T00:00:00Z",
            "2021-11-31T00:00:00Z",
            "2021-01-32T00:00:00Z",
            "2021-05-00T00:00:00Z",
            "2021-00-15T00:00:00Z",
            "2021-13-15T00:00:00Z",
        )) {
            val item = CborTextString(rolledOverDate, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertFalse(CborDateTime.isDateTime(item), "Expected calendar rollover rejection for $rolledOverDate")
            assertNull(item.toInstantOrNull())
            assertFailsWith<CborException> { item.toInstant() }
            assertFailsWith<CborException> { item.toOffsetDateTime() }
        }

        // 3. Fractional leap seconds (:60.) at 23:59 UTC vs outside 23:59 UTC
        val fracLeapHalf = CborTextString("2016-12-31T23:59:60.5Z", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(fracLeapHalf))
        assertEquals(Instant.ofEpochSecond(1483228799L, 500_000_000L), fracLeapHalf.toInstant())
        assertEquals(
            OffsetDateTime.of(2016, 12, 31, 23, 59, 59, 500_000_000, ZoneOffset.UTC),
            fracLeapHalf.toOffsetDateTime(),
        )

        val fracLeapSubNano = CborTextString("2016-12-31T23:59:60.1234567899Z", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(fracLeapSubNano))
        assertEquals(Instant.ofEpochSecond(1483228799L, 123_456_789L), fracLeapSubNano.toInstant())

        val fracLeapWithOffset = CborTextString("2017-01-01T00:59:60.25+01:00", tag = CborTag(CborTag.STANDARD_DATE_TIME))
        assertTrue(CborDateTime.isDateTime(fracLeapWithOffset))
        assertEquals(Instant.ofEpochSecond(1483228799L, 250_000_000L), fracLeapWithOffset.toInstant())
        assertEquals(
            OffsetDateTime.of(2017, 1, 1, 0, 59, 59, 250_000_000, ZoneOffset.ofHours(1)),
            fracLeapWithOffset.toOffsetDateTime(),
        )

        for (invalidFracLeap in listOf(
            "2016-12-31T22:59:60.5Z", // not 23:59 UTC
            "2016-12-31T23:58:60.5Z", // not minute 59 UTC
            "2016-12-31T23:59:60.5+01:00", // 22:59 UTC after offset subtraction
            "2016-12-31T23:59:60.Z", // empty fraction after decimal point
            "2016-12-31T23:59:61.0Z", // second 61
        )) {
            val item = CborTextString(invalidFracLeap, tag = CborTag(CborTag.STANDARD_DATE_TIME))
            assertFalse(CborDateTime.isDateTime(item), "Expected invalid fractional leap rejection for $invalidFracLeap")
            assertFailsWith<CborException> { item.toInstant() }
            assertFailsWith<CborException> { item.toOffsetDateTime() }
        }

        // 4. RFC 8949 §3.4.2: Tag 1 epoch date/time accepts only integer (major 0/1) or float (major 7),
        // rejecting Tag 2 / Tag 3 bignums such as c1c24101
        for (bignumEpochHex in listOf(
            "c1c24101", // 1(2(h'01'))
            "c1c34101", // 1(3(h'01'))
            "c1c249010000000000000000", // 1(2(2^64))
            "c1c349010000000000000000", // 1(3(-2^64 - 1))
        )) {
            val wire = bignumEpochHex.hexToByteArray()
            val item = Cbor.decodeFull(wire)
            assertFalse(CborDateTime.isDateTime(item), "Expected isDateTime=false for $bignumEpochHex")
            assertNull(CborDateTime.decodeInstantOrNull(item))
            assertNull(CborDateTime.decodeInstantOrNull(item, ignoreOuterTags = true))
            assertNull(item.toInstantOrNull())
            assertNull(item.toOffsetDateTimeOrNull())
            assertFailsWith<CborException> { CborDateTime.decodeEpochInstant(wire) }
            assertFailsWith<CborException> { CborDateTime.decodeEpochInstant(item) }
            assertFailsWith<CborException> { CborDateTime.decodeEpochInstant(item, ignoreOuterTags = true) }
            assertFailsWith<CborException> { CborDateTime.decodeInstant(wire) }
            assertFailsWith<CborException> { item.toInstant() }
            assertFailsWith<CborException> { item.toOffsetDateTime() }
        }
    }
}
