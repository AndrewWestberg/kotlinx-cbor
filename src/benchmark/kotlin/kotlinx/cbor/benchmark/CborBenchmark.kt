package kotlinx.cbor.benchmark

import com.google.iot.cbor.CborArray as TreeArray
import com.google.iot.cbor.CborByteString as TreeBytes
import com.google.iot.cbor.CborReader
import com.sun.management.ThreadMXBean
import kotlinx.cbor.CborChannel
import kotlinx.cbor.model.CborArray
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

@Volatile
private var consumed: Any? = null

private data class Workload(val name: String, val bytes: ByteArray, val rootSize: Int?)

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
 * Real ledger: use --mode=guild --warmup=3 --measurements=5 --iterations=1 and add -Xmx6g.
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
                "generated" -> listOf(integerArray(size), mixedArray(size))
                "guild", "preprod", "file" -> {
                    val path =
                        options["file"] ?: if (mode == "file") {
                            error(
                                "--mode=file requires --file=PATH"
                            )
                        } else {
                            "src/test/resources/$mode.cbor"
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
                else -> error("Unknown mode: $mode (generated, guild, preprod, file)")
            }
        println("java=${System.getProperty("java.runtime.version")} vm=${System.getProperty("java.vm.name")}")
        println("jvmArgs=${ManagementFactory.getRuntimeMXBean().inputArguments}")
        println("warmup=$warmup measurements=$measurements iterations=$iterations threadAllocatedBytes=${allocationBean != null}")
        println(
            "Channel setup allocates (iterations+1)*input bytes per round, outside operation timers; no wrap, no I/O, no encoding in timed regions."
        )
        println(
            "copy=channel.write or byte-array clone; parse=channel.read or reader creation+read; total includes timing/volatile consumption overhead, excludes setup."
        )
        println("workload,engine,round,bytes,setup_ns_per_round,copy_ns_per_op,parse_ns_per_op,total_ns_per_op,allocated_bytes_per_op")

        for (workload in workloads) {
            val bytes = workload.bytes
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            println("input=${workload.name} bytes=${bytes.size} sha256=$digest")
            // Runnable correctness check before warmup; validates full consumption and root shape.
            val checkChannel = CborChannel(bytes.size.toLong() + 1)
            checkChannel.write(ByteBuffer.wrap(bytes))
            val kotlinRoot = checkChannel.read()
            val checkReader = CborReader.createFromByteArray(bytes)
            val treeRoot = checkReader.readDataItem()
            check(checkReader.bytesParsed() == bytes.size.toLong())
            check(kotlinRoot.majorType.value == treeRoot.majorType)
            check(kotlinRoot.encodedSize() == bytes.size.toULong()) { "Kotlin parser did not consume the complete item" }
            workload.rootSize?.let {
                check((kotlinRoot as CborArray).size == it)
                check((treeRoot as TreeArray).size() == it)
            }
            consumed = kotlinRoot
            consumed = treeRoot

            val engines = listOf("channel", "cbortree", "cbortree-copy")
            val results = engines.associateWith { mutableListOf<Sample>() }
            for (round in 0 until warmup + measurements) {
                // Rotate order rather than always allowing one parser the hottest CPU.
                for (offset in engines.indices) {
                    val engine = engines[(round + offset) % engines.size]
                    val setupStart = System.nanoTime()
                    val channel =
                        if (engine == "channel") {
                            val capacity = Math.multiplyExact(bytes.size.toLong(), iterations.toLong() + 1)
                            require(capacity <= Int.MAX_VALUE) { "Channel round exceeds 2 GiB; reduce --iterations" }
                            CborChannel(capacity)
                        } else {
                            null
                        }
                    val input = ByteBuffer.wrap(bytes)
                    val setup = System.nanoTime() - setupStart
                    var copyTime = 0L
                    var parseTime = 0L
                    val allocationStart = allocated()
                    val totalStart = System.nanoTime()
                    repeat(iterations) {
                        val copyStart = System.nanoTime()
                        val parseInput =
                            when (engine) {
                                "channel" -> {
                                    input.rewind()
                                    channel!!.write(input)
                                    bytes
                                }
                                "cbortree-copy" -> bytes.clone()
                                else -> bytes
                            }
                        val parseStart = System.nanoTime()
                        copyTime += parseStart - copyStart
                        consumed = if (channel != null) channel.read() else CborReader.createFromByteArray(parseInput).readDataItem()
                        parseTime += System.nanoTime() - parseStart
                    }
                    val total = System.nanoTime() - totalStart
                    val allocationEnd = allocated()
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
                            "${workload.name},$engine,${round - warmup + 1},${bytes.size},${sample.setup},${sample.copy},${sample.parse},${sample.total},${sample.allocated}"
                        )
                    }
                }
            }
            for (engine in engines) {
                val samples = results.getValue(engine)

                fun median(select: (Sample) -> Long): Long = samples.map(select).sorted()[samples.size / 2]
                val nanos = median { it.total }
                val mibPerSecond = bytes.size.toDouble() * 1e9 / nanos / (1024 * 1024)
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
