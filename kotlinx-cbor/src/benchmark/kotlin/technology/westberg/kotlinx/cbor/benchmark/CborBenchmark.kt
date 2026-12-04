package technology.westberg.kotlinx.cbor.benchmark

import com.google.iot.cbor.CborArray as TreeArray
import com.google.iot.cbor.CborByteString as TreeBytes
import com.google.iot.cbor.CborMap as TreeMap
import com.google.iot.cbor.CborReader
import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborChannel
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

@Volatile
private var consumed: Any? = null

private data class Workload(val name: String, val bytes: ByteArray?, val rootSize: Int?, val file: Path? = null)

private class SegmentInput(private val source: MemorySegment) : InputStream() {
    private var position = 0L
    private val length = source.byteSize()

    override fun read(): Int = if (position == length) -1 else source.get(ValueLayout.JAVA_BYTE, position++).toInt() and 255
}

private data class Sample(val setup: Long, val copy: Long, val parse: Long, val total: Long, val allocated: Long)

/**
 * Standalone tree-construction benchmark; launch separate JVMs with identical options.
 * Scalar BigInteger/text materialization is deferred by Kotlin models; cbortree eagerly
 * constructs these values. Input copying is reported separately, not hidden in parse time.
 *
 * Run: ./gradlew -PisGithubActions -PcbortreeJar=../cbortree/build/libs/cbortree-0.5.0-NEWM-SNAPSHOT.jar
 * cborBenchmark '-PbenchmarkArgs=--mode=generated --size=10000 --warmup=15 --measurements=9 --iterations=50'
 * '-PbenchmarkJvmArgs=--enable-preview -XX:+UseG1GC'
 *
 * Ledger modes (guild, preprod, mainnet) fetch the pinned fixtures before timing unless --file is supplied.
 * Mainnet uses mapped memory and Java's InputStream API because it exceeds the JVM byte-array limit.
 * Use --iterations=1 and add -Xms8g -Xmx64g -XX:MaxDirectMemorySize=16g for mainnet.
 * Run ./gradlew -PisGithubActions ledgerTest for guild/preprod, or add -PmainnetFixture for all three.
 * Private release downloads require gh auth login (or GH_TOKEN), zstd, and sha256sum.
 * The sibling jar and its dependencies are benchmark-only, never production dependencies.
 */
fun main(args: Array<String>) =
    runBlocking {
        val options =
            args.associate { argument ->
                require(argument.startsWith("--") && '=' in argument) { "Use --name=value arguments" }
                argument.removePrefix("--").split('=', limit = 2).let { it[0] to it[1] }
            }
        require(options.keys.all { it in setOf("mode", "size", "warmup", "measurements", "iterations", "file") })
        val mode = options["mode"] ?: "generated"
        val size = (options["size"] ?: "10000").toInt().also { require(it > 0) }
        val warmup = (options["warmup"] ?: "5").toInt().also { require(it >= 0) }
        val measurements = (options["measurements"] ?: "7").toInt().also { require(it > 0) }
        val iterations = (options["iterations"] ?: if (mode == "generated") "20" else "1").toInt().also { require(it > 0) }
        val allocationBean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
        allocationBean?.let { if (!it.isThreadAllocatedMemoryEnabled) it.isThreadAllocatedMemoryEnabled = true }
        val thread = Thread.currentThread().threadId()

        fun allocated(): Long = allocationBean?.getThreadAllocatedBytes(thread) ?: -1L

        val workloads =
            when (mode) {
                "generated" -> listOf(integerArray(size), mixedArray(size), utxoMap(size), bignumMap(size))
                "mainnet" -> listOf(Workload("mainnet", null, 7, Path.of(options["file"] ?: "build/fixtures/mainnet.cbor")))
                "guild", "preprod", "file" -> {
                    val path =
                        options["file"] ?: if (mode == "file") {
                            error(
                                "--mode=file requires --file=PATH"
                            )
                        } else {
                            "build/fixtures/$mode.cbor"
                        }
                    val outer = Files.readAllBytes(Path.of(path))
                    val reader = CborReader.createFromByteArray(outer)
                    val root = reader.readDataItem()
                    check(reader.bytesParsed() == outer.size.toLong()) { "Ledger must contain exactly one CBOR item" }
                    val result = mutableListOf(Workload("$mode-outer", outer, null))
                    // Older exports wrap the ledger in root[1][0]; newer exports contain the ledger directly.
                    if (mode != "file" && root is TreeArray && root.size() == 2) {
                        val embedded = (root.listValue()[1] as? TreeArray)?.listValue()?.firstOrNull() as? TreeBytes
                        embedded?.let {
                            result += Workload("$mode-inner", it.toJavaObject(ByteArray::class.java), null)
                        }
                    }
                    result
                }
                else -> error("Unknown mode: $mode (generated, guild, preprod, mainnet, file)")
            }
        println("java=${System.getProperty("java.runtime.version")} vm=${System.getProperty("java.vm.name")}")
        println("jvmArgs=${ManagementFactory.getRuntimeMXBean().inputArguments}")
        println("warmup=$warmup measurements=$measurements iterations=$iterations threadAllocatedBytes=${allocationBean != null}")
        println(
            "Channel allocation and input loading are outside operation timers; no I/O or encoding in timed regions."
        )
        println(
            "copy=channel.write or byte-array clone; parse=channel.read or reader creation+read; total includes timing/volatile consumption overhead, excludes setup."
        )
        println("workload,engine,round,bytes,setup_ns_per_round,copy_ns_per_op,parse_ns_per_op,total_ns_per_op,allocated_bytes_per_op")

        for (workload in workloads) {
            val bytes = workload.bytes
            val mapped =
                workload.file?.let { path ->
                    require(iterations == 1) { "Mainnet requires --iterations=1" }
                    FileChannel.open(path).use { file ->
                        file.map(FileChannel.MapMode.READ_ONLY, 0, file.size(), Arena.ofAuto()).also { it.load() }
                    }
                }
            val length = mapped?.byteSize() ?: bytes!!.size.toLong()
            println("input=${workload.name} bytes=$length")
            if (bytes != null) {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                println("sha256=$digest")
                val checkChannel = CborChannel(length + 1)
                checkChannel.write(ByteBuffer.wrap(bytes))
                val kotlinRoot = checkChannel.read()
                val checkReader = CborReader.createFromByteArray(bytes)
                val treeRoot = checkReader.readDataItem()
                check(checkReader.bytesParsed() == length)
                check(kotlinRoot.majorType.value == treeRoot.majorType)
                check(kotlinRoot.encodedSize() == length.toULong())
                workload.rootSize?.let {
                    when (kotlinRoot) {
                        is CborArray -> {
                            check(kotlinRoot.size == it)
                            check((treeRoot as TreeArray).size() == it)
                        }
                        is CborMap -> {
                            check(kotlinRoot.size == it)
                            check((treeRoot as TreeMap).size() == it)
                        }
                        else -> error("Unexpected root type: ${kotlinRoot::class}")
                    }
                }
            } else {
                println("Java reads the same mapped input via InputStream; no Java byte-array copy trial.")
            }

            val engines =
                if (mapped == null) {
                    listOf(
                        "decode-full",
                        "channel",
                        "channel-bounded",
                        "token-stream",
                        "token-stream-full",
                        "cbortree",
                        "cbortree-copy",
                    )
                } else {
                    listOf("decode-full", "channel", "token-stream", "token-stream-full", "cbortree")
                }
            val results = engines.associateWith { mutableListOf<Sample>() }
            for (round in 0 until warmup + measurements) {
                // Rotate order rather than always allowing one parser the hottest CPU.
                for (offset in engines.indices) {
                    val engine = engines[(round + offset) % engines.size]
                    if (mapped != null) {
                        consumed = null
                        System.gc()
                    }
                    val setupStart = System.nanoTime()
                    val channel =
                        when (engine) {
                            "channel" -> {
                                val capacity = if (mapped != null) length else Math.multiplyExact(length, iterations.toLong() + 1)
                                CborChannel(capacity)
                            }
                            "channel-bounded" -> CborChannel(CborBytePipe.DEFAULT_CAPACITY)
                            else -> null
                        }
                    val isTokenStream = engine == "token-stream" || engine == "token-stream-full"
                    val tokenPipe = if (isTokenStream) CborBytePipe(CborBytePipe.DEFAULT_CAPACITY) else null
                    val tokenParser =
                        tokenPipe?.let {
                            val tracking = if (engine == "token-stream-full") MapKeyTracking.FULL else MapKeyTracking.NONE
                            CborParser(it, CborDecoderConfig(mapKeyTracking = tracking))
                        }
                    val input = bytes?.let(ByteBuffer::wrap)
                    var streamReader: CborReader? = null
                    val setup = System.nanoTime() - setupStart
                    var copyTime = 0L
                    var parseTime = 0L
                    val allocationStart = allocated()
                    val totalStart = System.nanoTime()
                    when (engine) {
                        "channel-bounded" -> {
                            repeat(iterations) {
                                coroutineScope {
                                    val writer =
                                        launch(start = CoroutineStart.UNDISPATCHED) {
                                            val pipe = channel!!.bytePipe
                                            if (mapped != null) {
                                                val src = mapped.asLongByteBuffer()
                                                while (src.hasRemaining()) {
                                                    val t0 = System.nanoTime()
                                                    val wrote = pipe.tryWriteAvailable(src)
                                                    if (wrote > 0L) {
                                                        copyTime += System.nanoTime() - t0
                                                    } else {
                                                        pipe.awaitWritableOrClosed()
                                                    }
                                                }
                                            } else {
                                                input!!.rewind()
                                                while (input.hasRemaining()) {
                                                    val t0 = System.nanoTime()
                                                    val wrote = pipe.tryWriteAvailable(input)
                                                    if (wrote > 0) {
                                                        copyTime += System.nanoTime() - t0
                                                    } else {
                                                        pipe.awaitWritableOrClosed()
                                                    }
                                                }
                                            }
                                        }
                                    val copyBeforeRead = copyTime
                                    val p0 = System.nanoTime()
                                    consumed = channel!!.read()
                                    val elapsedRead = System.nanoTime() - p0
                                    parseTime += maxOf(0L, elapsedRead - (copyTime - copyBeforeRead))
                                    writer.join()
                                }
                            }
                        }
                        "token-stream", "token-stream-full" -> {
                            repeat(iterations) {
                                coroutineScope {
                                    val writer =
                                        launch(start = CoroutineStart.UNDISPATCHED) {
                                            val pipe = tokenPipe!!
                                            if (mapped != null) {
                                                val src = mapped.asLongByteBuffer()
                                                while (src.hasRemaining()) {
                                                    val t0 = System.nanoTime()
                                                    val wrote = pipe.tryWriteAvailable(src)
                                                    if (wrote > 0L) {
                                                        copyTime += System.nanoTime() - t0
                                                    } else {
                                                        pipe.awaitWritableOrClosed()
                                                    }
                                                }
                                            } else {
                                                input!!.rewind()
                                                while (input.hasRemaining()) {
                                                    val t0 = System.nanoTime()
                                                    val wrote = pipe.tryWriteAvailable(input)
                                                    if (wrote > 0) {
                                                        copyTime += System.nanoTime() - t0
                                                    } else {
                                                        pipe.awaitWritableOrClosed()
                                                    }
                                                }
                                            }
                                        }
                                    val copyBeforeRead = copyTime
                                    val p0 = System.nanoTime()
                                    var tokCount = 0L
                                    var tok = tokenParser!!.nextToken() ?: error("Unexpected EOF in token-stream")
                                    tokCount++
                                    while (tok == CborTokenType.TAG) {
                                        tok = tokenParser.nextToken() ?: error("Unexpected EOF after tag")
                                        tokCount++
                                    }
                                    if (tok.isStructureStart) {
                                        while (tokenParser.nestingDepth > 0) {
                                            tokenParser.nextToken() ?: error("Unexpected EOF in container")
                                            tokCount++
                                        }
                                    } else if (tok == CborTokenType.BYTE_STRING || tok == CborTokenType.TEXT_STRING) {
                                        tokenParser.skipChildren()
                                    }
                                    consumed = tokCount
                                    val elapsedRead = System.nanoTime() - p0
                                    parseTime += maxOf(0L, elapsedRead - (copyTime - copyBeforeRead))
                                    writer.join()
                                }
                            }
                        }
                        else -> {
                            repeat(iterations) {
                                val copyStart = System.nanoTime()
                                val parseInput =
                                    when (engine) {
                                        "channel" -> {
                                            if (mapped != null) {
                                                channel!!.write(mapped.asLongByteBuffer())
                                            } else {
                                                input!!.rewind()
                                                channel!!.write(input)
                                            }
                                            bytes
                                        }
                                        "cbortree-copy" -> bytes!!.clone()
                                        else -> bytes
                                    }
                                val parseStart = System.nanoTime()
                                copyTime += parseStart - copyStart
                                consumed =
                                    when {
                                        engine == "decode-full" ->
                                            if (mapped != null) {
                                                Cbor.decodeFull(mapped.asLongByteBuffer())
                                            } else {
                                                Cbor.decodeFull(parseInput!!)
                                            }
                                        channel != null -> channel.read()
                                        mapped != null ->
                                            CborReader.createFromInputStream(SegmentInput(mapped)).let {
                                                streamReader = it
                                                it.readDataItem()
                                            }
                                        else -> CborReader.createFromByteArray(parseInput!!).readDataItem()
                                    }
                                parseTime += System.nanoTime() - parseStart
                            }
                        }
                    }
                    val total = System.nanoTime() - totalStart
                    val allocationEnd = allocated()
                    if (mapped != null) {
                        when (engine) {
                            "decode-full", "channel" -> {
                                val root = consumed as CborDataItem
                                check(root.encodedSize() == length.toULong())
                                workload.rootSize?.let {
                                    when (root) {
                                        is CborArray -> check(root.size == it)
                                        is CborMap -> check(root.size == it)
                                        else -> error("Unexpected root type: ${root::class}")
                                    }
                                }
                            }
                            "token-stream", "token-stream-full" -> {
                                check(tokenParser!!.streamOffset == length && (consumed as Long) > 0L)
                            }
                            else -> {
                                check(streamReader!!.bytesParsed() == length)
                                workload.rootSize?.let {
                                    when (val root = consumed) {
                                        is TreeArray -> check(root.size() == it)
                                        is TreeMap -> check(root.size() == it)
                                        else -> error("Unexpected tree root: $root")
                                    }
                                }
                            }
                        }
                    }
                    val sample =
                        Sample(
                            setup,
                            copyTime / iterations,
                            parseTime / iterations,
                            total / iterations,
                            if (allocationStart >= 0 && allocationEnd >= 0) (allocationEnd - allocationStart) / iterations else -1
                        )
                    if (round >= warmup) {
                        results.getValue(engine) += sample
                        println(
                            "${workload.name},$engine,${round - warmup + 1},$length,${sample.setup},${sample.copy},${sample.parse},${sample.total},${sample.allocated}"
                        )
                    }
                }
            }
            for (engine in engines) {
                val samples = results.getValue(engine)

                fun median(select: (Sample) -> Long): Long = samples.map(select).sorted()[samples.size / 2]
                val nanos = median { it.total }
                val mibPerSecond = length.toDouble() * 1e9 / nanos / (1024 * 1024)
                println(
                    "summary ${workload.name} $engine medianCopyNs=${median { it.copy }} medianParseNs=${median { it.parse }} medianTotalNs=$nanos minTotalNs=${samples.minOf { it.total }} maxTotalNs=${samples.maxOf { it.total }} medianAllocatedBytes=${median { it.allocated }} MiB/s=${String.format(
                        Locale.ROOT,
                        "%.2f",
                        mibPerSecond
                    )}"
                )
            }
        }
        check(consumed != null)
    }

// Generate the wire format independently of either model/encoder, once and deterministically.
private fun ByteArrayOutputStream.header(
    major: Int,
    value: Long
) {
    require(value >= 0)
    val width =
        when {
            value < 24 -> 0
            value <= 0xff -> 1
            value <= 0xffff -> 2
            value <= 0xffffffffL -> 4
            else -> 8
        }
    val info =
        when (width) {
            0 -> value.toInt()
            1 -> 24
            2 -> 25
            4 -> 26
            else -> 27
        }
    write((major shl 5) or info)
    for (shift in (width - 1) * 8 downTo 0 step 8) write((value ushr shift).toInt() and 0xff)
}

private fun integerArray(size: Int): Workload {
    val output = ByteArrayOutputStream()
    output.header(4, size.toLong())
    val values = longArrayOf(0, 23, 24, 255, 256, 65535, 65536, 0xffffffffL, 0x100000000L, Long.MAX_VALUE)
    repeat(size) { index -> output.header(if (index % 2 == 0) 0 else 1, values[index % values.size]) }
    return Workload("integer-array", output.toByteArray(), size)
}

private fun mixedArray(size: Int): Workload {
    val output = ByteArrayOutputStream()
    output.header(4, size.toLong())
    val text = "CBOR benchmark: café λ 日本語".toByteArray(Charsets.UTF_8)
    val payload = ByteArray(128) { (it * 31).toByte() }
    repeat(size) { index ->
        output.header(5, 4)
        output.header(0, 0)
        output.header(0, index.toLong())
        output.header(0, 1)
        output.header(3, text.size.toLong())
        output.write(text)
        output.header(0, 2)
        output.header(2, payload.size.toLong())
        output.write(payload)
        output.header(0, 3)
        output.header(4, 2)
        output.header(4, 2)
        output.header(0, index.toLong())
        output.header(1, index.toLong())
        output.header(4, 0)
    }
    return Workload("nested-maps-text-bytes", output.toByteArray(), size)
}

private fun utxoMap(size: Int): Workload {
    val output = ByteArrayOutputStream()
    output.header(5, size.toLong())
    val txId = ByteArray(32)
    val address = ByteArray(29) { (0x60 + (it * 17 and 0x1f)).toByte() }
    repeat(size) { index ->
        val txGroup = index ushr 2
        for (b in 0 until 32) {
            txId[b] = ((txGroup * 0x45d9f3b + b * 37) ushr ((b and 3) * 8)).toByte()
        }
        output.header(4, 2)
        output.header(2, 32)
        output.write(txId)
        output.header(0, (index and 3).toLong())
        output.header(4, 2)
        output.header(2, 29)
        output.write(address)
        output.header(0, 1_000_000L + index)
    }
    return Workload("utxo-map", output.toByteArray(), size)
}

private fun bignumMap(size: Int): Workload {
    val output = ByteArrayOutputStream()
    output.header(5, size.toLong())
    val magnitude = ByteArray(16)
    magnitude[0] = 0x01
    repeat(size) { index ->
        for (b in 1 until 16) {
            magnitude[b] = ((index * 0x27d4eb2d + b * 53) ushr ((b and 3) * 8)).toByte()
        }
        output.header(6, 2)
        output.header(2, 16)
        output.write(magnitude)
        output.header(0, index.toLong())
    }
    return Workload("bignum-map", output.toByteArray(), size)
}
