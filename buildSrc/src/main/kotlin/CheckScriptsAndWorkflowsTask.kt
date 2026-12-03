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
import org.gradle.api.tasks.Input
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
abstract class CheckScriptsAndWorkflowsTask : DefaultTask() {
    data class ResolvedTargets(
        val bashScripts: List<File>,
        val posixScripts: List<File>,
        val workflowFiles: List<File>,
        val dependabotFiles: List<File>,
        val otherGithubYamlFiles: List<File>,
    ) : Serializable

    abstract class ShellcheckIdentityValueSource : ValueSource<String, ShellcheckIdentityValueSource.Parameters> {
        interface Parameters : ValueSourceParameters {
            val pathEnv: Property<String>
        }

        override fun obtain(): String = ScriptAndWorkflowValidators.resolveShellcheckIdentity(parameters.pathEnv.orNull)
    }

    abstract class TargetDiscoveryValueSource : ValueSource<ResolvedTargets, TargetDiscoveryValueSource.Parameters> {
        interface Parameters : ValueSourceParameters {
            val rootDirectory: DirectoryProperty
            val useGit: Property<Boolean>
        }

        override fun obtain(): ResolvedTargets {
            val rootDir =
                parameters.rootDirectory
                    .get()
                    .asFile
                    .absoluteFile
                    .normalize()
            if (!rootDir.isDirectory) {
                return ResolvedTargets(
                    bashScripts = emptyList(),
                    posixScripts = emptyList(),
                    workflowFiles = emptyList(),
                    dependabotFiles = emptyList(),
                    otherGithubYamlFiles = emptyList(),
                )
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
            return partitionTargets(rootPath, discoveredFiles)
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
                if (!isCandidateRelativePath(relativePath)) {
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
                            if (isCandidateRelativePath(relativePath)) {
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
    }

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bashScripts: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val posixScripts: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val workflowFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dependabotFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val otherGithubYamlFiles: ConfigurableFileCollection

    @get:Input
    abstract val shellcheckIdentity: Property<String>

    @get:Input
    abstract val requireShellcheck: Property<Boolean>

    @get:Internal
    abstract val environmentPath: Property<String>

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun check() {
        val baseDir = rootDirectory.orNull?.asFile
        val effectivePath = if (environmentPath.isPresent) environmentPath.get() else System.getenv("PATH")
        val strictShellcheck = requireShellcheck.getOrElse(false)
        val violations = mutableListOf<String>()
        var checkedCount = 0

        fun displayPathFor(file: File): String =
            if (baseDir != null) {
                file.relativeToOrSelf(baseDir).invariantSeparatorsPath
            } else {
                file.invariantSeparatorsPath
            }

        for (file in sortedRegularFiles(bashScripts)) {
            checkedCount++
            violations +=
                ScriptAndWorkflowValidators.validateShellScript(
                    file = file,
                    displayPath = displayPathFor(file),
                    dialect = ScriptAndWorkflowValidators.ShellDialect.BASH,
                    pathEnv = effectivePath,
                    requireShellcheck = strictShellcheck,
                )
        }

        for (file in sortedRegularFiles(posixScripts)) {
            checkedCount++
            violations +=
                ScriptAndWorkflowValidators.validateShellScript(
                    file = file,
                    displayPath = displayPathFor(file),
                    dialect = ScriptAndWorkflowValidators.ShellDialect.POSIX_SH,
                    pathEnv = effectivePath,
                    requireShellcheck = strictShellcheck,
                )
        }

        for (file in sortedRegularFiles(workflowFiles)) {
            checkedCount++
            violations +=
                ScriptAndWorkflowValidators.validateYamlFile(
                    file = file,
                    displayPath = displayPathFor(file),
                    kind = ScriptAndWorkflowValidators.YamlKind.WORKFLOW,
                )
        }

        for (file in sortedRegularFiles(dependabotFiles)) {
            checkedCount++
            violations +=
                ScriptAndWorkflowValidators.validateYamlFile(
                    file = file,
                    displayPath = displayPathFor(file),
                    kind = ScriptAndWorkflowValidators.YamlKind.DEPENDABOT,
                )
        }

        for (file in sortedRegularFiles(otherGithubYamlFiles)) {
            checkedCount++
            violations +=
                ScriptAndWorkflowValidators.validateYamlFile(
                    file = file,
                    displayPath = displayPathFor(file),
                    kind = ScriptAndWorkflowValidators.YamlKind.GENERIC_GITHUB,
                )
        }

        val outFile = reportFile.get().asFile
        outFile.parentFile?.mkdirs()

        if (violations.isNotEmpty()) {
            outFile.writeText(violations.joinToString(separator = "\n", postfix = "\n"))
            throw GradleException(
                buildString {
                    appendLine("Script or workflow validation violations found (${violations.size}):")
                    violations.forEach { appendLine("  - $it") }
                }.trimEnd(),
            )
        }

        outFile.writeText("Checked $checkedCount script and workflow files (${shellcheckIdentity.getOrElse("unknown")}): OK\n")
    }

    private fun sortedRegularFiles(collection: ConfigurableFileCollection): List<File> =
        collection.files
            .filter { isRegularNonSymlink(it.toPath()) }
            .sortedBy(File::getAbsolutePath)

    companion object {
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

        internal fun partitionTargets(
            rootPath: Path,
            discoveredFiles: List<File>,
        ): ResolvedTargets {
            val bashScripts = ArrayList<File>()
            val posixScripts = ArrayList<File>()
            val workflowFiles = ArrayList<File>()
            val dependabotFiles = ArrayList<File>()
            val otherGithubYamlFiles = ArrayList<File>()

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
                when {
                    isBashScriptPath(relativePath) -> bashScripts += file
                    relativePath == "gradlew" -> posixScripts += file
                    isWorkflowYamlPath(relativePath) -> workflowFiles += file
                    isDependabotYamlPath(relativePath) -> dependabotFiles += file
                    isOtherGithubYamlPath(relativePath) -> otherGithubYamlFiles += file
                }
            }

            return ResolvedTargets(
                bashScripts = bashScripts,
                posixScripts = posixScripts,
                workflowFiles = workflowFiles,
                dependabotFiles = dependabotFiles,
                otherGithubYamlFiles = otherGithubYamlFiles,
            )
        }

        private fun isCandidateRelativePath(relativePath: String): Boolean =
            relativePath == "gradlew" ||
                isBashScriptPath(relativePath) ||
                isWorkflowYamlPath(relativePath) ||
                isDependabotYamlPath(relativePath) ||
                isOtherGithubYamlPath(relativePath)

        private fun isBashScriptPath(relativePath: String): Boolean =
            relativePath.startsWith("scripts/") && relativePath.lowercase(Locale.ROOT).endsWith(".sh")

        private fun isWorkflowYamlPath(relativePath: String): Boolean =
            relativePath.startsWith(".github/workflows/") &&
                '/' !in relativePath.removePrefix(".github/workflows/") &&
                isYamlPath(relativePath)

        private fun isDependabotYamlPath(relativePath: String): Boolean =
            relativePath == ".github/dependabot.yml" || relativePath == ".github/dependabot.yaml"

        private fun isOtherGithubYamlPath(relativePath: String): Boolean =
            relativePath.startsWith(".github/") &&
                !isWorkflowYamlPath(relativePath) &&
                !isDependabotYamlPath(relativePath) &&
                isYamlPath(relativePath)

        private fun isYamlPath(relativePath: String): Boolean {
            val lower = relativePath.lowercase(Locale.ROOT)
            return lower.endsWith(".yml") || lower.endsWith(".yaml")
        }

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
