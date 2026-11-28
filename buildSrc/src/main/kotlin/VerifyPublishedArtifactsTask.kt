import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import java.io.File
import java.util.jar.JarFile
import javax.xml.parsers.DocumentBuilderFactory

@CacheableTask
abstract class VerifyPublishedArtifactsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val stagingRepoDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dokkaHtmlDir: DirectoryProperty

    @get:Input
    abstract val groupId: Property<String>

    @get:Input
    abstract val projectVersion: Property<String>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    private data class ModuleExpectation(
        val artifactId: String,
        val expectedCompileDependencies: Set<String>,
        val requiredClassEntries: Set<String>,
        val requiredSourceEntries: Set<String>,
        val requiredJavadocEntries: Set<String>,
        val forbiddenPathSubstrings: Set<String>,
    )

    @TaskAction
    fun verify() {
        val stagingRoot = stagingRepoDir.get().asFile
        val htmlRoot = dokkaHtmlDir.get().asFile
        val expectedGroup = groupId.get()
        val expectedVersion = projectVersion.get()

        val modules =
            listOf(
                ModuleExpectation(
                    artifactId = "kotlinx-cbor",
                    expectedCompileDependencies = setOf("kotlinx-coroutines-core-jvm", "kotlin-stdlib"),
                    requiredClassEntries =
                        setOf(
                            "kotlinx/cbor/Cbor.class",
                            "kotlinx/cbor/CborChannel.class",
                            "kotlinx/cbor/CborDecoderConfig.class",
                            "kotlinx/cbor/CborEncoderConfig.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "kotlinx/cbor/Cbor.kt",
                            "kotlinx/cbor/CborChannel.kt",
                            "kotlinx/cbor/buffer/LongByteBuffer.kt",
                            "kotlinx/cbor/model/CborDataItem.kt",
                        ),
                    requiredJavadocEntries =
                        setOf(
                            "index.html",
                            "kotlinx/cbor/Cbor.html",
                            "kotlinx/cbor/CborChannel.html",
                            "kotlinx/cbor/CborDecoderConfig.html",
                            "kotlinx/cbor/CborEncoderConfig.html",
                        ),
                    forbiddenPathSubstrings = setOf("cardano"),
                ),
                ModuleExpectation(
                    artifactId = "kotlinx-cbor-cardano",
                    expectedCompileDependencies = setOf("kotlinx-cbor"),
                    requiredClassEntries =
                        setOf(
                            "kotlinx/cbor/cardano/KeepRaw.class",
                            "kotlinx/cbor/cardano/PlutusData.class",
                            "kotlinx/cbor/cardano/ledger/CardanoTransactionReader.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "kotlinx/cbor/cardano/KeepRaw.kt",
                            "kotlinx/cbor/cardano/PlutusData.kt",
                            "kotlinx/cbor/cardano/ledger/CardanoLedgerModels.kt",
                            "kotlinx/cbor/cardano/ledger/CardanoDijkstraModels.kt",
                        ),
                    requiredJavadocEntries =
                        setOf(
                            "index.html",
                            "kotlinx/cbor/cardano/KeepRaw.html",
                            "kotlinx/cbor/cardano/PlutusData.html",
                            "kotlinx/cbor/cardano/ledger/CardanoTransactionReader.html",
                        ),
                    forbiddenPathSubstrings = setOf("kotlinx/cbor/cardano/ouroboros/"),
                ),
            )

        val summaryLines = mutableListOf<String>()
        for (module in modules) {
            summaryLines += verifyStagedModule(stagingRoot, expectedGroup, expectedVersion, module)
        }
        summaryLines += verifyAggregatedDokkaHtml(htmlRoot)

        val outFile = reportFile.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(summaryLines.joinToString(separator = "\n", postfix = "\n"))
    }

    private fun verifyStagedModule(
        stagingRoot: File,
        expectedGroup: String,
        expectedVersion: String,
        spec: ModuleExpectation,
    ): String {
        val groupPath = expectedGroup.replace('.', '/')
        val moduleDir = stagingRoot.resolve("$groupPath/${spec.artifactId}")
        requireFile(moduleDir.resolve("maven-metadata.xml"), "Maven metadata for ${spec.artifactId}")

        val versionDir = moduleDir.resolve(expectedVersion)
        if (!versionDir.isDirectory) {
            throw GradleException("Missing staged version directory: ${versionDir.absolutePath}")
        }

        val sidecarSuffixes = listOf(".md5", ".sha1", ".sha256", ".sha512", ".asc")
        val primaryFiles =
            versionDir
                .listFiles()
                ?.filter { file ->
                    file.isFile && sidecarSuffixes.none { suffix -> file.name.endsWith(suffix) }
                }.orEmpty()

        val prefix = "${spec.artifactId}-"
        val pomFile = singleArtifact(primaryFiles, prefix, ".pom", versionDir)
        val moduleMetadataFile = singleArtifact(primaryFiles, prefix, ".module", versionDir)
        val javadocJarFile = singleArtifact(primaryFiles, prefix, "-javadoc.jar", versionDir)
        val sourcesJarFile = singleArtifact(primaryFiles, prefix, "-sources.jar", versionDir)
        val mainJarFiles =
            primaryFiles.filter {
                it.name.startsWith(prefix) &&
                    it.name.endsWith(".jar") &&
                    !it.name.endsWith("-javadoc.jar") &&
                    !it.name.endsWith("-sources.jar")
            }
        if (mainJarFiles.size != 1) {
            throw GradleException(
                "Expected exactly 1 main JAR for ${spec.artifactId} in ${versionDir.absolutePath}, found: ${mainJarFiles.map { it.name }}",
            )
        }
        val mainJarFile = mainJarFiles.single()

        for (artifact in listOf(pomFile, moduleMetadataFile, mainJarFile, sourcesJarFile, javadocJarFile)) {
            for (hashExt in listOf(".md5", ".sha1", ".sha256", ".sha512")) {
                requireFile(File(artifact.parentFile, "${artifact.name}$hashExt"), "Checksum $hashExt for ${artifact.name}")
            }
        }

        verifyPom(pomFile, expectedGroup, spec.artifactId, expectedVersion, spec.expectedCompileDependencies)
        verifyGradleModuleMetadata(moduleMetadataFile, javadocJarFile)
        verifyJarEntries(
            jarFile = mainJarFile,
            label = "${spec.artifactId} main JAR",
            requiredEntries = spec.requiredClassEntries,
            forbiddenSubstrings = spec.forbiddenPathSubstrings,
            requireHtmlEntries = false,
        )
        verifyJarEntries(
            jarFile = sourcesJarFile,
            label = "${spec.artifactId} sources JAR",
            requiredEntries = spec.requiredSourceEntries,
            forbiddenSubstrings = spec.forbiddenPathSubstrings,
            requireHtmlEntries = false,
        )
        val htmlCount =
            verifyJarEntries(
                jarFile = javadocJarFile,
                label = "${spec.artifactId} javadoc JAR",
                requiredEntries = spec.requiredJavadocEntries,
                forbiddenSubstrings = spec.forbiddenPathSubstrings,
                requireHtmlEntries = true,
            )

        return "Verified ${spec.artifactId}:$expectedVersion (javadocHtmlEntries=$htmlCount, javadocBytes=${javadocJarFile.length()})"
    }

    private fun singleArtifact(
        files: List<File>,
        prefix: String,
        suffix: String,
        versionDir: File,
    ): File {
        val matches = files.filter { it.name.startsWith(prefix) && it.name.endsWith(suffix) }
        if (matches.size != 1) {
            throw GradleException(
                "Expected exactly 1 '*$suffix' artifact with prefix '$prefix' in ${versionDir.absolutePath}, found: ${matches.map { it.name }}",
            )
        }
        return matches.single()
    }

    private fun verifyPom(
        pomFile: File,
        expectedGroup: String,
        expectedArtifactId: String,
        expectedVersion: String,
        expectedCompileDependencies: Set<String>,
    ) {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pomFile)
        val root = doc.documentElement
        root.normalize()

        checkEquals(expectedGroup, root.childText("groupId"), "${pomFile.name} groupId")
        checkEquals(expectedArtifactId, root.childText("artifactId"), "${pomFile.name} artifactId")
        checkEquals(expectedVersion, root.childText("version"), "${pomFile.name} version")
        requireNonBlank(root.childText("name"), "${pomFile.name} name")
        requireNonBlank(root.childText("description"), "${pomFile.name} description")
        requireNonBlank(root.childText("url"), "${pomFile.name} url")
        requireNonBlank(root.childElement("licenses").childElement("license").childText("name"), "${pomFile.name} license")
        requireNonBlank(root.childElement("developers").childElement("developer").childText("id"), "${pomFile.name} developer")
        requireNonBlank(root.childElement("scm").childText("url"), "${pomFile.name} scm.url")

        val depsNode = root.childElementOrNull("dependencies")
        val compileDeps =
            if (depsNode == null) {
                emptySet()
            } else {
                depsNode
                    .childElements("dependency")
                    .filter { (it.childTextOrNull("scope") ?: "compile") == "compile" }
                    .map { it.childText("artifactId") }
                    .toSet()
            }
        for (expectedDep in expectedCompileDependencies) {
            if (expectedDep !in compileDeps) {
                throw GradleException(
                    "Expected compile dependency '$expectedDep' in ${pomFile.name}, found: $compileDeps",
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyGradleModuleMetadata(
        moduleFile: File,
        javadocJarFile: File,
    ) {
        val parsed =
            JsonSlurper().parse(moduleFile) as? Map<String, Any?>
                ?: throw GradleException("Invalid JSON object in ${moduleFile.absolutePath}")
        val variants =
            parsed["variants"] as? List<Map<String, Any?>>
                ?: throw GradleException("Missing 'variants' array in ${moduleFile.absolutePath}")
        val variantByName = variants.associateBy { it["name"] as? String ?: "" }

        for (requiredVariant in listOf("apiElements", "runtimeElements", "sourcesElements", "javadocElements")) {
            if (requiredVariant !in variantByName) {
                throw GradleException(
                    "Missing '$requiredVariant' variant in ${moduleFile.name}; found variants: ${variantByName.keys}",
                )
            }
        }

        val javadocVariant = variantByName.getValue("javadocElements")
        val attributes =
            javadocVariant["attributes"] as? Map<String, Any?>
                ?: throw GradleException("Missing attributes on javadocElements in ${moduleFile.name}")
        checkEquals("documentation", attributes["org.gradle.category"]?.toString(), "${moduleFile.name} javadocElements category")
        checkEquals("javadoc", attributes["org.gradle.docstype"]?.toString(), "${moduleFile.name} javadocElements docstype")

        val files =
            javadocVariant["files"] as? List<Map<String, Any?>>
                ?: throw GradleException("Missing files array on javadocElements in ${moduleFile.name}")
        if (files.isEmpty()) {
            throw GradleException("Empty files array on javadocElements in ${moduleFile.name}")
        }
        val fileEntry = files.single()
        val url = fileEntry["url"] as? String ?: ""
        if (!url.endsWith("-javadoc.jar")) {
            throw GradleException("Expected javadocElements file url to end with '-javadoc.jar' in ${moduleFile.name}, got '$url'")
        }
        val recordedSize = (fileEntry["size"] as? Number)?.toLong() ?: 0L
        if (recordedSize <= 1024L || recordedSize != javadocJarFile.length()) {
            throw GradleException(
                "Unexpected javadocElements size in ${moduleFile.name}: recorded=$recordedSize, actual=${javadocJarFile.length()}",
            )
        }
        for (hashKey in listOf("sha512", "sha256", "sha1", "md5")) {
            requireNonBlank(fileEntry[hashKey]?.toString(), "${moduleFile.name} javadocElements $hashKey")
        }
    }

    private fun verifyJarEntries(
        jarFile: File,
        label: String,
        requiredEntries: Set<String>,
        forbiddenSubstrings: Set<String>,
        requireHtmlEntries: Boolean,
    ): Int {
        if (requireHtmlEntries && jarFile.length() <= 1024L) {
            throw GradleException("Expected populated $label (> 1024 bytes), got ${jarFile.length()} bytes at ${jarFile.absolutePath}")
        }
        JarFile(jarFile).use { jar ->
            if (jar.manifest == null) {
                throw GradleException("Missing META-INF/MANIFEST.MF in $label (${jarFile.absolutePath})")
            }
            val entries = jar.entries().asSequence().toList()
            val entryNames = entries.map { it.name }.toSet()
            val htmlEntries = entries.filter { !it.isDirectory && it.name.endsWith(".html") }
            if (requireHtmlEntries && htmlEntries.isEmpty()) {
                throw GradleException("Expected HTML documentation entries in $label (${jarFile.absolutePath}), found none")
            }
            for (required in requiredEntries) {
                val jarEntry =
                    jar.getJarEntry(required)
                        ?: throw GradleException("Missing required entry '$required' in $label (${jarFile.name})")
                val bytes = jar.getInputStream(jarEntry).use { it.readBytes() }
                if (bytes.isEmpty()) {
                    throw GradleException("Entry '$required' in $label (${jarFile.name}) is empty")
                }
            }
            for (forbidden in forbiddenSubstrings) {
                val offending = entryNames.filter { it.contains(forbidden, ignoreCase = forbidden == "cardano") }
                if (offending.isNotEmpty()) {
                    throw GradleException("Forbidden entries matching '$forbidden' found in $label: $offending")
                }
            }
            return htmlEntries.size
        }
    }

    private fun verifyAggregatedDokkaHtml(htmlRoot: File): String {
        requireFile(htmlRoot.resolve("index.html"), "Root Dokka index.html")
        requireFile(htmlRoot.resolve("kotlinx-cbor/index.html"), "Core module Dokka index.html")
        requireFile(htmlRoot.resolve("kotlinx-cbor-cardano/index.html"), "Cardano module Dokka index.html")

        val keepRawOfPage =
            htmlRoot.resolve("kotlinx-cbor-cardano/kotlinx.cbor.cardano/-keep-raw/-companion/of.html")
        requireFile(keepRawOfPage, "KeepRaw.Companion.of Dokka HTML page")
        assertCrossModuleLink(
            sourcePage = keepRawOfPage,
            htmlRoot = htmlRoot,
            targetModuleDirName = "kotlinx-cbor",
            expectedHrefFragment = "-cbor-encoder-config/",
            description = "KeepRaw.Companion.of -> CborEncoderConfig",
        )

        val decodeBlockTxPage =
            htmlRoot.resolve(
                "kotlinx-cbor-cardano/kotlinx.cbor.cardano.ledger/-cardano-transaction-reader/decode-block-transactions.html",
            )
        requireFile(decodeBlockTxPage, "CardanoTransactionReader.decodeBlockTransactions Dokka HTML page")
        assertCrossModuleLink(
            sourcePage = decodeBlockTxPage,
            htmlRoot = htmlRoot,
            targetModuleDirName = "kotlinx-cbor",
            expectedHrefFragment = "-cbor-decoder-config/",
            description = "CardanoTransactionReader.decodeBlockTransactions -> CborDecoderConfig",
        )

        val htmlFiles =
            htmlRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "html" }
                .toList()
        if (htmlFiles.isEmpty()) {
            throw GradleException("Expected generated HTML files under ${htmlRoot.absolutePath}")
        }
        return "Verified aggregated Dokka HTML (${htmlFiles.size} HTML pages) with cross-module links"
    }

    private fun assertCrossModuleLink(
        sourcePage: File,
        htmlRoot: File,
        targetModuleDirName: String,
        expectedHrefFragment: String,
        description: String,
    ) {
        val html = sourcePage.readText()
        val hrefRegex = Regex("""<a\b[^>]*\bhref="([^"]+)"[^>]*>""")
        val matchingHrefs =
            hrefRegex
                .findAll(html)
                .map { it.groupValues[1] }
                .filter { it.contains(expectedHrefFragment) }
                .toList()

        if (matchingHrefs.isEmpty()) {
            throw GradleException(
                "Missing clickable cross-module link ($description) containing '$expectedHrefFragment' in ${sourcePage.absolutePath}",
            )
        }

        val targetModuleRoot = htmlRoot.resolve(targetModuleDirName).canonicalFile
        for (rawHref in matchingHrefs) {
            val cleanRelPath = rawHref.substringBefore('#').substringBefore('?')
            val resolved = sourcePage.parentFile.resolve(cleanRelPath).canonicalFile
            if (!resolved.isFile || !resolved.path.startsWith(targetModuleRoot.path + File.separator)) {
                throw GradleException(
                    "Broken cross-module link ($description) href='$rawHref' in ${sourcePage.absolutePath} -> ${resolved.absolutePath}",
                )
            }
        }
    }

    private fun requireFile(
        file: File,
        description: String,
    ) {
        if (!file.isFile || file.length() == 0L) {
            throw GradleException("Missing or empty $description at ${file.absolutePath}")
        }
    }

    private fun requireNonBlank(
        value: String?,
        description: String,
    ) {
        if (value.isNullOrBlank()) {
            throw GradleException("Expected non-blank $description")
        }
    }

    private fun checkEquals(
        expected: String,
        actual: String?,
        description: String,
    ) {
        if (expected != actual) {
            throw GradleException("Expected $description to be '$expected', but was '$actual'")
        }
    }

    private fun Element.childElements(tag: String): List<Element> =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .filter { it.tagName == tag }

    private fun Element.childElementOrNull(tag: String): Element? = childElements(tag).firstOrNull()

    private fun Element.childElement(tag: String): Element =
        childElementOrNull(tag)
            ?: throw GradleException("Missing <$tag> element under <$tagName>")

    private fun Element.childTextOrNull(tag: String): String? = childElementOrNull(tag)?.textContent?.trim()

    private fun Element.childText(tag: String): String =
        childTextOrNull(tag)
            ?: throw GradleException("Missing <$tag> text under <$tagName>")
}
