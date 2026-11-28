import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

@CacheableTask
abstract class CheckLineEndingsTask : DefaultTask() {
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val crlfFiles: ConfigurableFileCollection

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun check() {
        val crlfSet = crlfFiles.files
        val candidateFiles =
            (sourceFiles.files + crlfSet)
                .filter(File::isFile)
                .sortedBy(File::getAbsolutePath)
        val baseDir = rootDirectory.orNull?.asFile
        val violations = mutableListOf<String>()
        var checkedCount = 0

        for (file in candidateFiles) {
            val bytes = file.readBytes()
            if (bytes.isEmpty() || bytes.any { it == NUL }) {
                continue
            }
            checkedCount++
            val displayPath =
                if (baseDir != null) {
                    file.relativeToOrSelf(baseDir).invariantSeparatorsPath
                } else {
                    file.invariantSeparatorsPath
                }
            val expectCrlf = file in crlfSet
            inspectBytes(displayPath, bytes, expectCrlf, violations)
        }

        val outFile = reportFile.get().asFile
        outFile.parentFile?.mkdirs()

        if (violations.isNotEmpty()) {
            outFile.writeText(violations.joinToString(separator = "\n", postfix = "\n"))
            throw GradleException(
                buildString {
                    appendLine("Line-ending or whitespace violations found (${violations.size}):")
                    violations.forEach { appendLine("  - $it") }
                }.trimEnd(),
            )
        }

        outFile.writeText("Checked $checkedCount text files: OK\n")
    }

    private fun inspectBytes(
        displayPath: String,
        bytes: ByteArray,
        expectCrlf: Boolean,
        violations: MutableList<String>,
    ) {
        var i = 0
        var line = 1
        var firstWrongEolLine = 0
        var firstBareCrLine = 0
        var firstTrailingWhitespaceLine = 0

        while (i < bytes.size) {
            val b = bytes[i]
            if (b == CR) {
                if (firstTrailingWhitespaceLine == 0 && i > 0 && isHorizontalWhitespace(bytes[i - 1])) {
                    firstTrailingWhitespaceLine = line
                }
                if (i + 1 < bytes.size && bytes[i + 1] == LF) {
                    if (!expectCrlf && firstWrongEolLine == 0) {
                        firstWrongEolLine = line
                    }
                    i += 2
                    line++
                } else {
                    if (firstBareCrLine == 0) {
                        firstBareCrLine = line
                    }
                    i++
                    line++
                }
            } else if (b == LF) {
                if (firstTrailingWhitespaceLine == 0 && i > 0 && isHorizontalWhitespace(bytes[i - 1])) {
                    firstTrailingWhitespaceLine = line
                }
                if (expectCrlf && firstWrongEolLine == 0) {
                    firstWrongEolLine = line
                }
                i++
                line++
            } else {
                i++
            }
        }

        val lastByte = bytes[bytes.size - 1]
        if (firstTrailingWhitespaceLine == 0 && lastByte != LF && lastByte != CR && isHorizontalWhitespace(lastByte)) {
            firstTrailingWhitespaceLine = line
        }

        if (firstWrongEolLine != 0) {
            if (expectCrlf) {
                violations += "$displayPath:$firstWrongEolLine: expected CRLF line endings, found LF"
            } else {
                violations += "$displayPath:$firstWrongEolLine: expected LF line endings, found CRLF"
            }
        }
        if (firstBareCrLine != 0) {
            violations += "$displayPath:$firstBareCrLine: found bare CR line ending"
        }
        if (firstTrailingWhitespaceLine != 0) {
            violations += "$displayPath:$firstTrailingWhitespaceLine: found trailing whitespace"
        }
        if (expectCrlf) {
            if (bytes.size < 2 || bytes[bytes.size - 2] != CR || bytes[bytes.size - 1] != LF) {
                violations += "$displayPath: missing final CRLF newline"
            }
        } else if (lastByte != LF) {
            violations += "$displayPath: missing final LF newline"
        }
    }

    private fun isHorizontalWhitespace(b: Byte): Boolean = b == SPACE || b == TAB

    companion object {
        private const val NUL: Byte = 0
        private const val TAB: Byte = '\t'.code.toByte()
        private const val LF: Byte = '\n'.code.toByte()
        private const val CR: Byte = '\r'.code.toByte()
        private const val SPACE: Byte = ' '.code.toByte()
    }
}
