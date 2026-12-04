package technology.westberg.kotlinx.cbor.samples

import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.CborChannel
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import java.io.ByteArrayOutputStream

fun main() =
    runBlocking {
        val out = ByteArrayOutputStream()
        CborGenerator.toOutputStream(out, CborEncoderConfig.DEFAULT).use { gen ->
            gen.writeStartArrayBlocking(2L)
            gen.writeTextStringBlocking("slot")
            gen.writeLongBlocking(42L)
            gen.writeEndArrayBlocking()
        }
        val encoded = out.toByteArray()

        CborParser.fromBytes(encoded, CborDecoderConfig.DEFAULT).use { parser ->
            check(parser.nextTokenBlocking() == CborTokenType.START_ARRAY)
            check(parser.nextTokenBlocking() == CborTokenType.TEXT_STRING)
            check(parser.readTextBlocking() == "slot")
            check(parser.nextTokenBlocking() == CborTokenType.UNSIGNED_INTEGER)
            check(parser.longValue == 42L)
            check(parser.nextTokenBlocking() == CborTokenType.END_ARRAY)
        }

        val channel = CborChannel(256L)
        channel.write(LongByteBuffer.wrap(encoded))
        channel.close()
        val streamed = channel.readFull() as CborArray
        check(streamed.getString(0) == "slot" && streamed.getLong(1) == 42L)
    }
