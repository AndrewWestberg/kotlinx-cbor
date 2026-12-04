import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

@CacheableTask
abstract class VerifyReadmeSamplesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val readmeFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sampleFiles: ConfigurableFileCollection

    @get:Input
    abstract val expectedReadmePaths: ListProperty<String>

    @get:Input
    abstract val expectedProjectVersion: Property<String>

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val rootDir =
            rootDirectory
                .get()
                .asFile
                .absoluteFile
                .normalize()
        val readmeByPath =
            readmeFiles.files
                .filter(File::isFile)
                .associateBy { it.absoluteFile.normalize().relativeTo(rootDir).invariantSeparatorsPath }
        val sampleByPath =
            sampleFiles.files
                .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
                .associateBy { it.absoluteFile.normalize().relativeTo(rootDir).invariantSeparatorsPath }

        val violations =
            verifyAll(
                readmeTextsByPath = readmeByPath.mapValues { (_, file) -> file.readText(Charsets.UTF_8) },
                sampleTextsByPath = sampleByPath.mapValues { (_, file) -> file.readText(Charsets.UTF_8) },
                expectedReadmes = expectedReadmePaths.get(),
                expectedVersion = expectedProjectVersion.get(),
            )

        val out = reportFile.get().asFile
        out.parentFile?.mkdirs()
        if (violations.isNotEmpty()) {
            out.writeText(violations.joinToString(separator = "\n", postfix = "\n"))
            throw GradleException(
                buildString {
                    appendLine("README sample verification failed (${violations.size} violation(s)):")
                    violations.forEach { appendLine("  - $it") }
                }.trimEnd(),
            )
        }

        out.writeText(
            "Verified ${expectedReadmePaths.get().size} README guides across ${sampleByPath.size} compiled sample files: OK\n",
        )
    }

    companion object {
        private val SAMPLE_MARKER_REGEX = Regex("""^<!--\s*sample:\s*(\S+)\s*-->$""")
        private const val GRADLE_SETUP_MARKER = "<!-- gradle-setup -->"
        private val FENCE_OPEN_REGEX = Regex("""^```(\S*)(?:\s+(.*))?$""")
        private val PACKAGE_LINE_REGEX = Regex("""^package\s+[A-Za-z_][A-Za-z0-9_.]*\s*;?$""")
        private const val REQUIRED_LOCAL_PUBLISH_SNIPPET = "publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false"

        fun extractSampleSnippet(sampleSource: String): String {
            val normalized = sampleSource.replace("\r\n", "\n").trimEnd('\n')
            val lines = normalized.split('\n')
            var startIndex = 0
            while (startIndex < lines.size && lines[startIndex].isBlank()) {
                startIndex++
            }
            if (startIndex < lines.size && PACKAGE_LINE_REGEX.matches(lines[startIndex].trim())) {
                startIndex++
                while (startIndex < lines.size && lines[startIndex].isBlank()) {
                    startIndex++
                }
            }
            return lines.subList(startIndex, lines.size).joinToString("\n")
        }

        fun verifyAll(
            readmeTextsByPath: Map<String, String>,
            sampleTextsByPath: Map<String, String>,
            expectedReadmes: List<String>,
            expectedVersion: String,
        ): List<String> {
            val violations = mutableListOf<String>()
            val referencedSamples = mutableSetOf<String>()

            for (readmePath in expectedReadmes) {
                val rawContent = readmeTextsByPath[readmePath]
                if (rawContent == null) {
                    violations += "$readmePath: missing required onboarding guide"
                    continue
                }
                val content = rawContent.replace("\r\n", "\n")
                if (!content.contains(expectedVersion)) {
                    violations += "$readmePath: missing current project coordinates version '$expectedVersion'"
                }
                if (!content.contains(REQUIRED_LOCAL_PUBLISH_SNIPPET)) {
                    violations += "$readmePath: missing unsigned local publishing command '$REQUIRED_LOCAL_PUBLISH_SNIPPET'"
                }

                val lines = content.split('\n')
                var lineIndex = 0
                var pendingSamplePath: String? = null
                var pendingSampleMarkerLine = 0
                var pendingGradleSetup = false
                var pendingGradleSetupLine = 0
                var kotlinSampleCount = 0
                var javaSampleCount = 0

                while (lineIndex < lines.size) {
                    val line = lines[lineIndex]
                    val lineNo = lineIndex + 1
                    val trimmed = line.trim()

                    val sampleMarkerMatch = SAMPLE_MARKER_REGEX.matchEntire(trimmed)
                    if (sampleMarkerMatch != null) {
                        if (pendingSamplePath != null) {
                            violations +=
                                "$readmePath:$pendingSampleMarkerLine: dangling <!-- sample: $pendingSamplePath --> without fenced code block"
                        }
                        if (pendingGradleSetup) {
                            violations +=
                                "$readmePath:$pendingGradleSetupLine: dangling $GRADLE_SETUP_MARKER without fenced code block"
                            pendingGradleSetup = false
                        }
                        pendingSamplePath = sampleMarkerMatch.groupValues[1]
                        pendingSampleMarkerLine = lineNo
                        lineIndex++
                        continue
                    }

                    if (trimmed == GRADLE_SETUP_MARKER) {
                        if (pendingSamplePath != null) {
                            violations +=
                                "$readmePath:$pendingSampleMarkerLine: dangling <!-- sample: $pendingSamplePath --> without fenced code block"
                            pendingSamplePath = null
                        }
                        pendingGradleSetup = true
                        pendingGradleSetupLine = lineNo
                        lineIndex++
                        continue
                    }

                    val fenceMatch = FENCE_OPEN_REGEX.matchEntire(trimmed)
                    if (fenceMatch != null) {
                        val language = fenceMatch.groupValues[1].lowercase()
                        val inlineMeta = fenceMatch.groupValues[2].trim()
                        val inlineSamplePath =
                            inlineMeta
                                .split(Regex("""\s+"""))
                                .firstOrNull { it.startsWith("sample=") }
                                ?.substringAfter("sample=")
                                ?.takeIf(String::isNotEmpty)

                        val fenceStartLine = lineNo
                        lineIndex++
                        val blockLines = mutableListOf<String>()
                        var closedFence = false
                        while (lineIndex < lines.size) {
                            if (lines[lineIndex].trim() == "```") {
                                closedFence = true
                                break
                            }
                            blockLines += lines[lineIndex]
                            lineIndex++
                        }
                        if (!closedFence) {
                            violations += "$readmePath:$fenceStartLine: unclosed code fence"
                            break
                        }

                        val effectiveSamplePath = pendingSamplePath ?: inlineSamplePath
                        val isGradleSetup = pendingGradleSetup
                        pendingSamplePath = null
                        pendingGradleSetup = false

                        val blockBody = blockLines.joinToString("\n").trimEnd('\n')
                        if (effectiveSamplePath != null) {
                            when (language) {
                                "kotlin" -> {
                                    kotlinSampleCount++
                                    if (!effectiveSamplePath.endsWith(".kt")) {
                                        violations +=
                                            "$readmePath:$fenceStartLine: kotlin fence references non-.kt sample '$effectiveSamplePath'"
                                    }
                                }

                                "java" -> {
                                    javaSampleCount++
                                    if (!effectiveSamplePath.endsWith(".java")) {
                                        violations +=
                                            "$readmePath:$fenceStartLine: java fence references non-.java sample '$effectiveSamplePath'"
                                    }
                                }

                                else -> {
                                    violations +=
                                        "$readmePath:$fenceStartLine: sample '$effectiveSamplePath' must use ```kotlin or ```java fence (got '$language')"
                                }
                            }

                            referencedSamples += effectiveSamplePath
                            val sampleText = sampleTextsByPath[effectiveSamplePath]
                            if (sampleText == null) {
                                violations +=
                                    "$readmePath:$fenceStartLine: referenced sample '$effectiveSamplePath' does not exist in samples source sets"
                            } else {
                                val expectedBody = extractSampleSnippet(sampleText)
                                if (blockBody != expectedBody) {
                                    violations +=
                                        formatSnippetMismatch(
                                            readmePath = readmePath,
                                            fenceStartLine = fenceStartLine,
                                            samplePath = effectiveSamplePath,
                                            expected = expectedBody,
                                            actual = blockBody,
                                        )
                                }
                            }
                        } else if (isGradleSetup) {
                            if (language != "kotlin" || !blockBody.contains("dependencies {")) {
                                violations +=
                                    "$readmePath:$fenceStartLine: $GRADLE_SETUP_MARKER is only allowed above Gradle Kotlin DSL 'dependencies {' blocks"
                            }
                        } else if (language == "kotlin" || language == "java") {
                            violations +=
                                "$readmePath:$fenceStartLine: untagged ```$language block; add <!-- sample: <path> --> (or $GRADLE_SETUP_MARKER for Gradle dependencies)"
                        }

                        lineIndex++
                        continue
                    }

                    if (trimmed.isNotEmpty()) {
                        if (pendingSamplePath != null) {
                            violations +=
                                "$readmePath:$pendingSampleMarkerLine: <!-- sample: $pendingSamplePath --> must immediately precede a ```kotlin or ```java fence"
                            pendingSamplePath = null
                        }
                        if (pendingGradleSetup) {
                            violations +=
                                "$readmePath:$pendingGradleSetupLine: $GRADLE_SETUP_MARKER must immediately precede a ```kotlin fence"
                            pendingGradleSetup = false
                        }
                    }

                    lineIndex++
                }

                if (pendingSamplePath != null) {
                    violations +=
                        "$readmePath:$pendingSampleMarkerLine: dangling <!-- sample: $pendingSamplePath --> at end of file"
                }
                if (pendingGradleSetup) {
                    violations +=
                        "$readmePath:$pendingGradleSetupLine: dangling $GRADLE_SETUP_MARKER at end of file"
                }
                if (kotlinSampleCount == 0) {
                    violations += "$readmePath: expected at least one tagged Kotlin sample block"
                }
                if (javaSampleCount == 0) {
                    violations += "$readmePath: expected at least one tagged Java 21 sample block"
                }
            }

            val unreferencedSamples = (sampleTextsByPath.keys - referencedSamples).sorted()
            for (unreferenced in unreferencedSamples) {
                violations += "$unreferenced: sample source is not referenced by any README.md <!-- sample: ... --> block"
            }

            return violations
        }

        private fun formatSnippetMismatch(
            readmePath: String,
            fenceStartLine: Int,
            samplePath: String,
            expected: String,
            actual: String,
        ): String {
            val expectedLines = expected.split('\n')
            val actualLines = actual.split('\n')
            val maxLines = maxOf(expectedLines.size, actualLines.size)
            for (i in 0 until maxLines) {
                val exp = expectedLines.getOrNull(i)
                val act = actualLines.getOrNull(i)
                if (exp != act) {
                    val diffLine = i + 1
                    return "$readmePath:$fenceStartLine diverges from $samplePath at snippet line $diffLine " +
                        "(expected=${exp?.let { "'$it'" } ?: "<EOF>"}, actual=${act?.let { "'$it'" } ?: "<EOF>"})"
                }
            }
            return "$readmePath:$fenceStartLine diverges from $samplePath"
        }
    }
}
