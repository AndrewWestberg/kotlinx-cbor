import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.IOException
import java.io.Serializable
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

@CacheableTask
abstract class CheckLineEndingsTask : DefaultTask() {
    data class ResolvedPaths(
        val sourceFiles: List<File>,
        val crlfFiles: List<File>,
    ) : Serializable

    abstract class PathDiscoveryValueSource : ValueSource<ResolvedPaths, PathDiscoveryValueSource.Parameters> {
        interface Parameters : ValueSourceParameters {
            val rootDirectory: DirectoryProperty
            val useGit: Property<Boolean>
        }

        override fun obtain(): ResolvedPaths {
            val rootDir =
                parameters.rootDirectory
                    .get()
                    .asFile
                    .absoluteFile
                    .normalize()
            if (!rootDir.isDirectory) {
                return ResolvedPaths(emptyList(), emptyList())
            }
            val rootPath = rootDir.toPath()
            val shouldQueryGit =
                parameters.useGit.getOrElse(false) &&
                    InstallGitHookTask.resolveCommonGitDir(rootDir) != null
            val discoveredFiles =
                if (shouldQueryGit) {
                    discoverGitTrackedFiles(rootDir, rootPath) ?: walkRegularFiles(rootPath)
                } else {
                    walkRegularFiles(rootPath)
                }
            return partitionFiles(rootPath, discoveredFiles)
        }

        private fun discoverGitTrackedFiles(
            rootDir: File,
            rootPath: Path,
        ): List<File>? {
            val stdoutBytes =
                try {
                    val processBuilder =
                        ProcessBuilder("git", "--no-pager", "ls-files", "-z")
                            .directory(rootDir)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                    processBuilder.environment().keys.removeAll(GIT_LOCAL_ENV_VARS)
                    val process = processBuilder.start()
                    process.outputStream.close()
                    val output = process.inputStream.use { it.readAllBytes() }
                    val exitCode = process.waitFor()
                    if (exitCode != 0) {
                        return null
                    }
                    output
                } catch (_: IOException) {
                    return null
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }

            val files = ArrayList<File>()
            val ancestorCache = HashMap<Path, Boolean>()
            val rawListing = stdoutBytes.toString(Charsets.UTF_8)
            for (entry in rawListing.split('\u0000')) {
                if (entry.isEmpty()) {
                    continue
                }
                val relativePath =
                    entry
                        .replace('\\', '/')
                        .removePrefix("./")
                        .trimStart('/')
                if (relativePath.isEmpty() || isExcludedBinaryPath(relativePath)) {
                    continue
                }
                val candidatePath = rootPath.resolve(relativePath).normalize()
                if (!isRegularNonSymlinkUnderRoot(rootPath, candidatePath, ancestorCache)) {
                    continue
                }
                files += candidatePath.toFile()
            }
            return files
        }

        private fun walkRegularFiles(rootPath: Path): List<File> {
            val files = ArrayList<File>()
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (dir != rootPath) {
                            if (attrs.isSymbolicLink) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            val dirName = dir.fileName?.toString()
                            if (dirName != null && dirName in SKIPPED_DIRECTORIES) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                            val relativePath =
                                rootPath
                                    .relativize(file)
                                    .toString()
                                    .replace(File.separatorChar, '/')
                            if (relativePath.isNotEmpty() && !isExcludedBinaryPath(relativePath)) {
                                files += file.toFile()
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult {
                        if (Files.isSymbolicLink(file) || Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                            return FileVisitResult.CONTINUE
                        }
                        throw exc
                    }
                },
            )
            return files
        }

        private fun partitionFiles(
            rootPath: Path,
            discoveredFiles: List<File>,
        ): ResolvedPaths {
            val lfFiles = ArrayList<File>()
            val batFiles = ArrayList<File>()
            val sortedUniqueFiles =
                discoveredFiles
                    .map { it.absoluteFile.normalize() }
                    .distinct()
                    .sortedBy(File::getPath)
            for (file in sortedUniqueFiles) {
                val relativePath =
                    rootPath
                        .relativize(file.toPath())
                        .toString()
                        .replace(File.separatorChar, '/')
                if (isCrlfPath(relativePath)) {
                    batFiles += file
                } else {
                    lfFiles += file
                }
            }
            return ResolvedPaths(
                sourceFiles = lfFiles,
                crlfFiles = batFiles,
            )
        }
    }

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
                .filter { file ->
                    isRegularNonSymlink(file.toPath()) && !isExcludedBinaryPath(file.name)
                }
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
        private const val CRLF_EXTENSION: String = ".bat"

        private val EXCLUDED_BINARY_EXTENSIONS =
            listOf(
                ".jar",
                ".cbor",
                ".zst",
            )

        private val SKIPPED_DIRECTORIES =
            setOf(
                ".git",
                ".gradle",
                ".kotlin",
                "build",
                "out",
            )

        private val GIT_LOCAL_ENV_VARS =
            listOf(
                "GIT_ALTERNATE_OBJECT_DIRECTORIES",
                "GIT_COMMON_DIR",
                "GIT_DIR",
                "GIT_INDEX_FILE",
                "GIT_OBJECT_DIRECTORY",
                "GIT_PREFIX",
                "GIT_WORK_TREE",
            )

        private fun isExcludedBinaryPath(path: String): Boolean {
            val lower = path.lowercase(Locale.ROOT)
            return EXCLUDED_BINARY_EXTENSIONS.any(lower::endsWith)
        }

        private fun isCrlfPath(path: String): Boolean = path.lowercase(Locale.ROOT).endsWith(CRLF_EXTENSION)

        private fun isRegularNonSymlink(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

        private fun isRegularNonSymlinkUnderRoot(
            rootPath: Path,
            candidatePath: Path,
            ancestorCache: MutableMap<Path, Boolean>,
        ): Boolean {
            if (!candidatePath.startsWith(rootPath) || candidatePath == rootPath) {
                return false
            }
            if (!isRegularNonSymlink(candidatePath)) {
                return false
            }
            val parent = candidatePath.parent ?: return true
            return isNonSymlinkAncestorChain(rootPath, parent, ancestorCache)
        }

        private fun isNonSymlinkAncestorChain(
            rootPath: Path,
            dir: Path,
            cache: MutableMap<Path, Boolean>,
        ): Boolean {
            if (dir == rootPath || !dir.startsWith(rootPath)) {
                return dir == rootPath
            }
            cache[dir]?.let { return it }
            val parentOk =
                dir.parent?.let { parent ->
                    isNonSymlinkAncestorChain(rootPath, parent, cache)
                } ?: false
            val ok = parentOk && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
            cache[dir] = ok
            return ok
        }
    }
}
