import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

class CleanDirectoryAction(
    private val targetDirectory: Provider<Directory>,
) : Action<Task> {
    override fun execute(task: Task) {
        val dir = targetDirectory.get().asFile
        if (dir.exists()) {
            if (!dir.deleteRecursively()) {
                throw GradleException("Failed to clean staging directory: ${dir.absolutePath}")
            }
        }
    }
}

internal object StagedPublicationDigests {
    data class ChecksumSpec(
        val extension: String,
        val algorithm: String,
        val hexLength: Int,
    )

    data class ComputedDigests(
        val md5: String,
        val sha1: String,
        val sha256: String,
        val sha512: String,
    ) {
        fun byExtension(extension: String): String =
            when (extension) {
                ".md5" -> md5
                ".sha1" -> sha1
                ".sha256" -> sha256
                ".sha512" -> sha512
                else -> error("Unsupported checksum extension: $extension")
            }

        fun byModuleHashKey(hashKey: String): String =
            when (hashKey) {
                "md5" -> md5
                "sha1" -> sha1
                "sha256" -> sha256
                "sha512" -> sha512
                else -> error("Unsupported .module hash key: $hashKey")
            }
    }

    val CHECKSUM_SPECS: List<ChecksumSpec> =
        listOf(
            ChecksumSpec(extension = ".md5", algorithm = "MD5", hexLength = 32),
            ChecksumSpec(extension = ".sha1", algorithm = "SHA-1", hexLength = 40),
            ChecksumSpec(extension = ".sha256", algorithm = "SHA-256", hexLength = 64),
            ChecksumSpec(extension = ".sha512", algorithm = "SHA-512", hexLength = 128),
        )

    val CHECKSUM_EXTENSIONS: List<String> = CHECKSUM_SPECS.map(ChecksumSpec::extension)

    fun isChecksumSidecar(fileName: String): Boolean = CHECKSUM_EXTENSIONS.any(fileName::endsWith)

    fun computeDigests(file: File): ComputedDigests {
        val bytes = file.readBytes()
        return ComputedDigests(
            md5 = digestBytes(bytes, "MD5"),
            sha1 = digestBytes(bytes, "SHA-1"),
            sha256 = digestBytes(bytes, "SHA-256"),
            sha512 = digestBytes(bytes, "SHA-512"),
        )
    }

    fun sha256Text(text: String): String = digestBytes(text.toByteArray(Charsets.UTF_8), "SHA-256")

    fun verifySidecarsForFile(targetFile: File): ComputedDigests {
        if (!targetFile.isFile || targetFile.length() == 0L) {
            throw GradleException("Missing or empty staged file at ${targetFile.absolutePath}")
        }
        val computed = computeDigests(targetFile)
        for (spec in CHECKSUM_SPECS) {
            val sidecarFile = File(targetFile.parentFile, "${targetFile.name}${spec.extension}")
            if (!sidecarFile.isFile || sidecarFile.length() == 0L) {
                throw GradleException(
                    "Missing or empty ${spec.extension} checksum sidecar for ${targetFile.name} at ${sidecarFile.absolutePath}",
                )
            }
            val recorded = sidecarFile.readText(Charsets.UTF_8).trimEnd('\r', '\n')
            if (!isLowercaseHex(recorded, spec.hexLength)) {
                throw GradleException(
                    "Invalid ${spec.algorithm} sidecar format in ${sidecarFile.absolutePath}: " +
                        "expected ${spec.hexLength} lowercase hex characters, got '$recorded'",
                )
            }
            val expected = computed.byExtension(spec.extension)
            if (recorded != expected) {
                throw GradleException(
                    "Checksum mismatch for ${targetFile.name}${spec.extension} at ${sidecarFile.absolutePath}: " +
                        "expected $expected, got $recorded",
                )
            }
        }
        return computed
    }

    fun isLowercaseHex(
        value: String,
        expectedLength: Int,
    ): Boolean =
        value.length == expectedLength &&
            value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }

    fun parseXmlDocument(xmlFile: File): Element {
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
        val doc =
            try {
                factory.newDocumentBuilder().parse(xmlFile)
            } catch (ex: Exception) {
                throw GradleException("Malformed XML in ${xmlFile.absolutePath}: ${ex.message}", ex)
            }
        val root = doc.documentElement
        root.normalize()
        return root
    }

    fun Element.childElements(tag: String): List<Element> =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .filter { it.tagName == tag }

    fun Element.childElementOrNull(tag: String): Element? = childElements(tag).firstOrNull()

    fun Element.childElement(tag: String): Element =
        childElementOrNull(tag)
            ?: throw GradleException("Missing <$tag> element under <$tagName>")

    fun Element.childTextOrNull(tag: String): String? = childElementOrNull(tag)?.textContent?.trim()

    fun Element.childText(tag: String): String =
        childTextOrNull(tag)
            ?: throw GradleException("Missing <$tag> text under <$tagName>")

    private fun digestBytes(
        bytes: ByteArray,
        algorithm: String,
    ): String {
        val digest = MessageDigest.getInstance(algorithm).digest(bytes)
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
}

@UntrackedTask(
    because = "Staged Maven repositories contain wall-clock -SNAPSHOT timestamps that must be verified and normalized before caching",
)
abstract class GenerateStagedManifestTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagingRepoDirs: ConfigurableFileCollection

    @get:Input
    abstract val groupId: Property<String>

    @get:Input
    abstract val projectVersion: Property<String>

    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val expectedGroup = groupId.get()
        val expectedVersion = projectVersion.get()
        val isSnapshot = expectedVersion.endsWith("-SNAPSHOT")
        val baseVersion = expectedVersion.removeSuffix("-SNAPSHOT")
        val snapshotFileTokenRegex =
            if (isSnapshot) {
                Regex(
                    """-${Regex.escape(baseVersion)}-\d{8}\.\d{6}-[1-9]\d*(?=(-sources\.jar|-javadoc\.jar|\.jar|\.pom|\.module)(?:\.(?:asc|md5|sha1|sha256|sha512))*$)""",
                )
            } else {
                null
            }

        val sortedRoots =
            stagingRepoDirs.files
                .sortedWith(compareBy({ ownerLabel(it) }, { it.invariantSeparatorsPath }))

        val lines = mutableListOf<String>()
        lines += "format=1"
        lines += "group=$expectedGroup"
        lines += "version=$expectedVersion"

        for (stagingRoot in sortedRoots) {
            val owner = ownerLabel(stagingRoot)
            if (!stagingRoot.isDirectory) {
                lines += "$owner\tMISSING_STAGING_DIR"
                continue
            }

            val allFiles =
                stagingRoot
                    .walkTopDown()
                    .filter(File::isFile)
                    .sortedBy { it.relativeTo(stagingRoot).invariantSeparatorsPath }
                    .toList()

            if (allFiles.isEmpty()) {
                lines += "$owner\tEMPTY_STAGING_DIR"
                continue
            }

            // Detect any orphan checksum sidecars whose target file is missing.
            for (file in allFiles) {
                val checksumExt = StagedPublicationDigests.CHECKSUM_EXTENSIONS.firstOrNull(file.name::endsWith)
                if (checksumExt != null) {
                    val targetName = file.name.removeSuffix(checksumExt)
                    val targetFile = File(file.parentFile, targetName)
                    if (!targetFile.isFile) {
                        throw GradleException(
                            "Orphan checksum sidecar without target file '$targetName' at ${file.absolutePath}",
                        )
                    }
                }
            }

            val nonChecksumFiles = allFiles.filterNot { StagedPublicationDigests.isChecksumSidecar(it.name) }
            val digestsByFile = LinkedHashMap<File, StagedPublicationDigests.ComputedDigests>(nonChecksumFiles.size)
            for (targetFile in nonChecksumFiles) {
                digestsByFile[targetFile] = StagedPublicationDigests.verifySidecarsForFile(targetFile)
            }

            val normalizedMetadataDigestByFile = LinkedHashMap<File, String>()
            for (targetFile in nonChecksumFiles) {
                if (targetFile.name == "maven-metadata.xml") {
                    normalizedMetadataDigestByFile[targetFile] =
                        normalizeMavenMetadataDigest(
                            metadataFile = targetFile,
                            expectedVersion = expectedVersion,
                            isSnapshot = isSnapshot,
                            baseVersion = baseVersion,
                        )
                }
            }

            val rootEntries = mutableListOf<String>()
            for (file in allFiles) {
                val relPath = file.relativeTo(stagingRoot).invariantSeparatorsPath
                val normalizedRelPath =
                    if (snapshotFileTokenRegex != null) {
                        snapshotFileTokenRegex.replace(relPath, "-$expectedVersion")
                    } else {
                        relPath
                    }
                val checksumExt = StagedPublicationDigests.CHECKSUM_EXTENSIONS.firstOrNull(file.name::endsWith)
                val entryDescriptor =
                    if (checksumExt != null) {
                        val targetFile = File(file.parentFile, file.name.removeSuffix(checksumExt))
                        val normalizedMetaDigest = normalizedMetadataDigestByFile[targetFile]
                        if (normalizedMetaDigest != null) {
                            "sidecar=$checksumExt\tnormalizedTargetSha256=$normalizedMetaDigest"
                        } else {
                            val targetDigests = digestsByFile.getValue(targetFile)
                            "sidecar=$checksumExt\tdigest=${targetDigests.byExtension(checksumExt)}"
                        }
                    } else if (file.name == "maven-metadata.xml") {
                        val normalizedMetaDigest = normalizedMetadataDigestByFile.getValue(file)
                        "normalizedMetadataSha256=$normalizedMetaDigest"
                    } else {
                        val computed = digestsByFile.getValue(file)
                        "size=${file.length()}\tsha256=${computed.sha256}"
                    }
                rootEntries += "$owner/$normalizedRelPath\t$entryDescriptor"
            }
            rootEntries.sort()
            lines += rootEntries
        }

        val outFile = manifestFile.get().asFile
        outFile.parentFile?.mkdirs()
        outFile.writeText(lines.joinToString(separator = "\n", postfix = "\n"), Charsets.UTF_8)
    }

    private fun ownerLabel(stagingRoot: File): String =
        stagingRoot.parentFile?.parentFile?.name ?: stagingRoot.name

    private fun normalizeMavenMetadataDigest(
        metadataFile: File,
        expectedVersion: String,
        isSnapshot: Boolean,
        baseVersion: String,
    ): String {
        val root =
            with(StagedPublicationDigests) {
                parseXmlDocument(metadataFile)
            }
        val canonicalSummary =
            with(StagedPublicationDigests) {
                buildString {
                    append("tag=").appendLine(root.tagName)
                    append("modelVersion=").appendLine(root.getAttribute("modelVersion"))
                    append("groupId=").appendLine(root.childTextOrNull("groupId").orEmpty())
                    append("artifactId=").appendLine(root.childTextOrNull("artifactId").orEmpty())
                    val artifactId = root.childTextOrNull("artifactId").orEmpty()
                    append("version=").appendLine(root.childTextOrNull("version").orEmpty())

                    val versioning = root.childElementOrNull("versioning")
                    if (versioning == null) {
                        appendLine("versioning=<missing>")
                    } else {
                        append("latest=").appendLine(versioning.childTextOrNull("latest").orEmpty())
                        append("release=").appendLine(versioning.childTextOrNull("release").orEmpty())
                        val lastUpdated = versioning.childTextOrNull("lastUpdated").orEmpty()
                        val normalizedLastUpdated =
                            if (LAST_UPDATED_REGEX.matches(lastUpdated)) "<LAST_UPDATED>" else "INVALID:$lastUpdated"
                        append("lastUpdated=").appendLine(normalizedLastUpdated)

                        val versionsElement = versioning.childElementOrNull("versions")
                        if (versionsElement != null) {
                            val versions = versionsElement.childElements("version").map { it.textContent.trim() }
                            append("versions=").appendLine(versions.joinToString(","))
                        }

                        val snapshot = versioning.childElementOrNull("snapshot")
                        var expectedSnapshotValue: String? = null
                        if (snapshot != null) {
                            val timestamp = snapshot.childTextOrNull("timestamp").orEmpty()
                            val buildNumber = snapshot.childTextOrNull("buildNumber").orEmpty()
                            val validSnapshot =
                                isSnapshot &&
                                    SNAPSHOT_TIMESTAMP_REGEX.matches(timestamp) &&
                                    BUILD_NUMBER_REGEX.matches(buildNumber)
                            if (validSnapshot) {
                                expectedSnapshotValue = "$baseVersion-$timestamp-$buildNumber"
                                appendLine("snapshot=<SNAPSHOT_TS>-<BUILD_NUM>")
                            } else {
                                append("snapshot=INVALID:").append(timestamp).append(':').appendLine(buildNumber)
                            }
                        }

                        val snapshotVersionsElement = versioning.childElementOrNull("snapshotVersions")
                        if (snapshotVersionsElement != null) {
                            val normalizedEntries =
                                snapshotVersionsElement
                                    .childElements("snapshotVersion")
                                    .map { sv ->
                                        val classifier = sv.childTextOrNull("classifier").orEmpty()
                                        val extension = sv.childTextOrNull("extension").orEmpty()
                                        val value = sv.childTextOrNull("value").orEmpty()
                                        val updated = sv.childTextOrNull("updated").orEmpty()
                                        val expectedFileName =
                                            if (classifier.isEmpty()) {
                                                "$artifactId-$value.$extension"
                                            } else {
                                                "$artifactId-$value-$classifier.$extension"
                                            }
                                        val matchesStagedFile =
                                            expectedSnapshotValue != null &&
                                                value == expectedSnapshotValue &&
                                                File(metadataFile.parentFile, expectedFileName).isFile
                                        val normalizedValue =
                                            if (matchesStagedFile) expectedVersion else "UNMATCHED:$value"
                                        val normalizedUpdated =
                                            if (LAST_UPDATED_REGEX.matches(updated)) "<UPDATED>" else "INVALID:$updated"
                                        "$classifier|$extension|$normalizedValue|$normalizedUpdated"
                                    }.sorted()
                            normalizedEntries.forEach { entry ->
                                append("snapshotVersion=").appendLine(entry)
                            }
                        }
                    }
                }
            }
        return StagedPublicationDigests.sha256Text(canonicalSummary)
    }

    companion object {
        private val LAST_UPDATED_REGEX = Regex("""^\d{14}$""")
        private val SNAPSHOT_TIMESTAMP_REGEX = Regex("""^\d{8}\.\d{6}$""")
        private val BUILD_NUMBER_REGEX = Regex("""^[1-9]\d*$""")
    }
}
