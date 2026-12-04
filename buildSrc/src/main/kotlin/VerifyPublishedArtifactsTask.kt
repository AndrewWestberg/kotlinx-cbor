import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.jar.JarFile

@CacheableTask
abstract class VerifyPublishedArtifactsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val stagedManifestFile: RegularFileProperty

    @get:Internal
    abstract val stagingRepoDirs: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dokkaHtmlDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val coreAbiFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dslAbiFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cardanoAbiFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cardanoDslAbiFile: RegularFileProperty

    @get:Input
    abstract val groupId: Property<String>

    @get:Input
    abstract val projectVersion: Property<String>

    @get:Input
    abstract val coroutinesVersion: Property<String>

    @get:Input
    abstract val kotlinVersion: Property<String>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    private data class PomDependencyCoord(
        val groupId: String,
        val artifactId: String,
        val version: String,
        val scope: String,
    ) {
        override fun toString(): String = "$groupId:$artifactId:$version ($scope)"
    }

    private data class ModuleExpectation(
        val artifactId: String,
        val expectedPomDependencies: Set<PomDependencyCoord>,
        val expectedModuleDependencies: Set<String>,
        val requiredClassEntries: Set<String>,
        val requiredSourceEntries: Set<String>,
        val requiredJavadocEntries: Set<String>,
        val requiredJavadocSubstrings: Map<String, Set<String>> = emptyMap(),
        val forbiddenPathSubstrings: Set<String>,
        val allowedPackageDirs: Set<String>? = null,
    )

    @TaskAction
    fun verify() {
        val manifest = stagedManifestFile.get().asFile
        requireFile(manifest, "Staged publication manifest")

        val stagingDirs = stagingRepoDirs.files
        val htmlRoot = dokkaHtmlDir.get().asFile
        val coreAbi = coreAbiFile.get().asFile
        val dslAbi = dslAbiFile.get().asFile
        val cardanoAbi = cardanoAbiFile.get().asFile
        val cardanoDslAbi = cardanoDslAbiFile.get().asFile
        requireFile(coreAbi, "Core ABI baseline")
        requireFile(dslAbi, "DSL ABI baseline")
        requireFile(cardanoAbi, "Cardano ABI baseline")
        requireFile(cardanoDslAbi, "Cardano DSL ABI baseline")
        val coreAbiJavadocEntries = extractRequiredJavadocEntriesFromAbi(coreAbi.readText())
        val dslAbiJavadocEntries = extractRequiredJavadocEntriesFromAbi(dslAbi.readText())
        val cardanoAbiJavadocEntries = extractRequiredJavadocEntriesFromAbi(cardanoAbi.readText())
        val cardanoDslAbiJavadocEntries = extractRequiredJavadocEntriesFromAbi(cardanoDslAbi.readText())
        val expectedGroup = groupId.get()
        val expectedVersion = projectVersion.get()
        val expectedCoroutinesVersion = coroutinesVersion.get()
        val expectedKotlinVersion = kotlinVersion.get()

        val modules =
            listOf(
                ModuleExpectation(
                    artifactId = "kotlinx-cbor",
                    expectedPomDependencies =
                        setOf(
                            PomDependencyCoord(
                                groupId = "org.jetbrains.kotlinx",
                                artifactId = "kotlinx-coroutines-core-jvm",
                                version = expectedCoroutinesVersion,
                                scope = "compile",
                            ),
                            PomDependencyCoord(
                                groupId = "org.jetbrains.kotlin",
                                artifactId = "kotlin-stdlib",
                                version = expectedKotlinVersion,
                                scope = "compile",
                            ),
                        ),
                    expectedModuleDependencies =
                        setOf(
                            "org.jetbrains.kotlinx:kotlinx-coroutines-core:$expectedCoroutinesVersion",
                            "org.jetbrains.kotlin:kotlin-stdlib:$expectedKotlinVersion",
                        ),
                    requiredClassEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/Cbor.class",
                            "technology/westberg/kotlinx/cbor/CborChannel.class",
                            "technology/westberg/kotlinx/cbor/CborDecoderConfig.class",
                            "technology/westberg/kotlinx/cbor/CborEncoderConfig.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/Cbor.kt",
                            "technology/westberg/kotlinx/cbor/CborChannel.kt",
                            "technology/westberg/kotlinx/cbor/buffer/LongByteBuffer.kt",
                            "technology/westberg/kotlinx/cbor/model/CborDataItem.kt",
                        ),
                    requiredJavadocEntries =
                        coreAbiJavadocEntries +
                            setOf(
                                "index.html",
                                "allclasses.html",
                                "package-list",
                                "element-list",
                                "technology/westberg/kotlinx/cbor/Cbor.html",
                                "technology/westberg/kotlinx/cbor/CborChannel.html",
                                "technology/westberg/kotlinx/cbor/CborDecoderConfig.html",
                                "technology/westberg/kotlinx/cbor/CborEncoderConfig.html",
                            ),
                    requiredJavadocSubstrings =
                        mapOf(
                            "technology/westberg/kotlinx/cbor/CborChannel.html" to
                                setOf("https://kotlinlang.org/api/kotlinx.coroutines/"),
                        ),
                    forbiddenPathSubstrings = setOf("cardano", "TrustedSlice", "samples/"),
                    allowedPackageDirs =
                        setOf(
                            "technology/westberg/kotlinx/cbor",
                            "technology/westberg/kotlinx/cbor/buffer",
                            "technology/westberg/kotlinx/cbor/canonical",
                            "technology/westberg/kotlinx/cbor/ktx",
                            "technology/westberg/kotlinx/cbor/model",
                        ),
                ),
                ModuleExpectation(
                    artifactId = "kotlinx-cbor-dsl",
                    expectedPomDependencies =
                        setOf(
                            PomDependencyCoord(
                                groupId = expectedGroup,
                                artifactId = "kotlinx-cbor",
                                version = expectedVersion,
                                scope = "compile",
                            ),
                            PomDependencyCoord(
                                groupId = "org.jetbrains.kotlin",
                                artifactId = "kotlin-stdlib",
                                version = expectedKotlinVersion,
                                scope = "compile",
                            ),
                        ),
                    expectedModuleDependencies =
                        setOf(
                            "$expectedGroup:kotlinx-cbor:$expectedVersion",
                            "org.jetbrains.kotlin:kotlin-stdlib:$expectedKotlinVersion",
                        ),
                    requiredClassEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/dsl/CborDsl.class",
                            "technology/westberg/kotlinx/cbor/dsl/CborArrayBuilder.class",
                            "technology/westberg/kotlinx/cbor/dsl/CborMapBuilder.class",
                            "technology/westberg/kotlinx/cbor/dsl/CborStreamWriter.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/dsl/CborDsl.kt",
                            "technology/westberg/kotlinx/cbor/dsl/CborValueFactories.kt",
                            "technology/westberg/kotlinx/cbor/dsl/CborArrayDsl.kt",
                            "technology/westberg/kotlinx/cbor/dsl/CborMapDsl.kt",
                            "technology/westberg/kotlinx/cbor/dsl/CborStreamDsl.kt",
                        ),
                    requiredJavadocEntries =
                        dslAbiJavadocEntries +
                            setOf(
                                "index.html",
                                "allclasses.html",
                                "package-list",
                                "element-list",
                                "technology/westberg/kotlinx/cbor/dsl/CborDsl.html",
                                "technology/westberg/kotlinx/cbor/dsl/CborArrayBuilder.html",
                                "technology/westberg/kotlinx/cbor/dsl/CborMapBuilder.html",
                                "technology/westberg/kotlinx/cbor/dsl/CborStreamWriter.html",
                            ),
                    forbiddenPathSubstrings = setOf("cardano", "TrustedSlice", "samples/"),
                    allowedPackageDirs =
                        setOf(
                            "technology/westberg/kotlinx/cbor/dsl",
                        ),
                ),
                ModuleExpectation(
                    artifactId = "kotlinx-cbor-cardano",
                    expectedPomDependencies =
                        setOf(
                            PomDependencyCoord(
                                groupId = expectedGroup,
                                artifactId = "kotlinx-cbor",
                                version = expectedVersion,
                                scope = "compile",
                            ),
                            PomDependencyCoord(
                                groupId = "org.jetbrains.kotlin",
                                artifactId = "kotlin-stdlib",
                                version = expectedKotlinVersion,
                                scope = "compile",
                            ),
                        ),
                    expectedModuleDependencies =
                        setOf(
                            "$expectedGroup:kotlinx-cbor:$expectedVersion",
                            "org.jetbrains.kotlin:kotlin-stdlib:$expectedKotlinVersion",
                        ),
                    requiredClassEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/KeepRaw.class",
                            "technology/westberg/kotlinx/cbor/cardano/PlutusData.class",
                            "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/KeepRaw.kt",
                            "technology/westberg/kotlinx/cbor/cardano/PlutusData.kt",
                            "technology/westberg/kotlinx/cbor/cardano/CborSet.kt",
                            "technology/westberg/kotlinx/cbor/cardano/CborOrderedMap.kt",
                            "technology/westberg/kotlinx/cbor/cardano/CardanoIntervals.kt",
                            "technology/westberg/kotlinx/cbor/cardano/CardanoEra.kt",
                            "technology/westberg/kotlinx/cbor/cardano/CborItemCodecs.kt",
                            "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoLedgerModels.kt",
                            "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoDijkstraModels.kt",
                        ),
                    requiredJavadocEntries =
                        cardanoAbiJavadocEntries +
                            setOf(
                                "index.html",
                                "allclasses.html",
                                "package-list",
                                "element-list",
                                "technology/westberg/kotlinx/cbor/cardano/KeepRaw.html",
                                "technology/westberg/kotlinx/cbor/cardano/PlutusData.html",
                                "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader.html",
                            ),
                    forbiddenPathSubstrings =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/ouroboros/",
                            "kotlinx/cbor/cardano/ouroboros/",
                            "TrustedSlice",
                            "samples/",
                        ),
                    allowedPackageDirs =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano",
                            "technology/westberg/kotlinx/cbor/cardano/ledger",
                        ),
                ),
                ModuleExpectation(
                    artifactId = "kotlinx-cbor-cardano-dsl",
                    expectedPomDependencies =
                        setOf(
                            PomDependencyCoord(
                                groupId = expectedGroup,
                                artifactId = "kotlinx-cbor-cardano",
                                version = expectedVersion,
                                scope = "compile",
                            ),
                            PomDependencyCoord(
                                groupId = expectedGroup,
                                artifactId = "kotlinx-cbor-dsl",
                                version = expectedVersion,
                                scope = "compile",
                            ),
                            PomDependencyCoord(
                                groupId = "org.jetbrains.kotlin",
                                artifactId = "kotlin-stdlib",
                                version = expectedKotlinVersion,
                                scope = "compile",
                            ),
                        ),
                    expectedModuleDependencies =
                        setOf(
                            "$expectedGroup:kotlinx-cbor-cardano:$expectedVersion",
                            "$expectedGroup:kotlinx-cbor-dsl:$expectedVersion",
                            "org.jetbrains.kotlin:kotlin-stdlib:$expectedKotlinVersion",
                        ),
                    requiredClassEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoCborDsl.class",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/PlutusDataScope.class",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/NativeScriptScope.class",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoTxBodyBuilder.class",
                        ),
                    requiredSourceEntries =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoCborDsl.kt",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/PlutusDataDsl.kt",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/NativeScriptDsl.kt",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoTxDsl.kt",
                            "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoDslHelpers.kt",
                        ),
                    requiredJavadocEntries =
                        cardanoDslAbiJavadocEntries +
                            setOf(
                                "index.html",
                                "allclasses.html",
                                "package-list",
                                "element-list",
                                "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoCborDsl.html",
                                "technology/westberg/kotlinx/cbor/cardano/dsl/PlutusDataScope.html",
                                "technology/westberg/kotlinx/cbor/cardano/dsl/NativeScriptScope.html",
                                "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoTxBodyBuilder.html",
                            ),
                    forbiddenPathSubstrings =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/ouroboros/",
                            "kotlinx/cbor/cardano/ouroboros/",
                            "TrustedSlice",
                            "samples/",
                        ),
                    allowedPackageDirs =
                        setOf(
                            "technology/westberg/kotlinx/cbor/cardano/dsl",
                        ),
                ),
            )

        if (stagingDirs.size != modules.size) {
            throw GradleException(
                "Expected ${modules.size} isolated module staging directories, found ${stagingDirs.size}: $stagingDirs",
            )
        }

        val summaryLines = mutableListOf<String>()
        for (module in modules) {
            val moduleStagingRoot = resolveModuleStagingRoot(stagingDirs, expectedGroup, module.artifactId)
            summaryLines += verifyStagedModule(moduleStagingRoot, expectedGroup, expectedVersion, module)
        }
        summaryLines += verifyAggregatedDokkaHtml(htmlRoot)

        val outFile = reportFile.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(summaryLines.joinToString(separator = "\n", postfix = "\n"))
    }

    private fun resolveModuleStagingRoot(
        stagingDirs: Set<File>,
        expectedGroup: String,
        artifactId: String,
    ): File {
        val groupPath = expectedGroup.replace('.', '/')
        val byOwnerDir = stagingDirs.filter { it.parentFile?.parentFile?.name == artifactId }
        val resolved =
            if (byOwnerDir.size == 1) {
                byOwnerDir.single()
            } else {
                val byContent = stagingDirs.filter { it.resolve("$groupPath/$artifactId").isDirectory }
                if (byContent.size != 1) {
                    throw GradleException(
                        "Unable to resolve unique staging directory for '$artifactId' in $stagingDirs",
                    )
                }
                byContent.single()
            }
        if (!resolved.isDirectory) {
            throw GradleException("Missing staging directory for '$artifactId' at ${resolved.absolutePath}")
        }
        return resolved
    }

    private fun verifyStagedModule(
        stagingRoot: File,
        expectedGroup: String,
        expectedVersion: String,
        spec: ModuleExpectation,
    ): String {
        val groupPath = expectedGroup.replace('.', '/')
        val moduleDir = stagingRoot.resolve("$groupPath/${spec.artifactId}")
        if (!moduleDir.isDirectory) {
            throw GradleException("Missing staged module directory for ${spec.artifactId}: ${moduleDir.absolutePath}")
        }

        val moduleMetadataXml = moduleDir.resolve("maven-metadata.xml")
        requireFile(moduleMetadataXml, "Maven metadata for ${spec.artifactId}")
        StagedPublicationDigests.verifySidecarsForFile(moduleMetadataXml)
        verifyModuleMavenMetadata(moduleMetadataXml, expectedGroup, spec.artifactId, expectedVersion)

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

        val primaryArtifacts = listOf(pomFile, moduleMetadataFile, mainJarFile, sourcesJarFile, javadocJarFile)
        val computedArtifactDigests =
            primaryArtifacts.associateWith { artifact ->
                StagedPublicationDigests.verifySidecarsForFile(artifact)
            }

        val isSnapshot = expectedVersion.endsWith("-SNAPSHOT")
        val expectedPrimaryFileSet =
            if (isSnapshot) {
                val snapshotMetadataXml = versionDir.resolve("maven-metadata.xml")
                requireFile(snapshotMetadataXml, "Snapshot Maven metadata for ${spec.artifactId}:$expectedVersion")
                StagedPublicationDigests.verifySidecarsForFile(snapshotMetadataXml)
                verifySnapshotMavenMetadata(
                    snapshotMetadataXml = snapshotMetadataXml,
                    expectedGroup = expectedGroup,
                    expectedArtifactId = spec.artifactId,
                    expectedVersion = expectedVersion,
                    pomFile = pomFile,
                    moduleMetadataFile = moduleMetadataFile,
                    mainJarFile = mainJarFile,
                    sourcesJarFile = sourcesJarFile,
                    javadocJarFile = javadocJarFile,
                )
                (primaryArtifacts + snapshotMetadataXml).toSet()
            } else {
                checkEquals("${spec.artifactId}-$expectedVersion.pom", pomFile.name, "staged POM filename")
                checkEquals("${spec.artifactId}-$expectedVersion.module", moduleMetadataFile.name, "staged .module filename")
                checkEquals("${spec.artifactId}-$expectedVersion.jar", mainJarFile.name, "staged main JAR filename")
                checkEquals("${spec.artifactId}-$expectedVersion-sources.jar", sourcesJarFile.name, "staged sources JAR filename")
                checkEquals("${spec.artifactId}-$expectedVersion-javadoc.jar", javadocJarFile.name, "staged javadoc JAR filename")
                primaryArtifacts.toSet()
            }

        if (primaryFiles.toSet() != expectedPrimaryFileSet) {
            val unexpected = primaryFiles.toSet() - expectedPrimaryFileSet
            throw GradleException(
                "Unexpected staged files in ${versionDir.absolutePath}: ${unexpected.map(File::getName)}",
            )
        }

        verifyStagingTreeIsolation(
            stagingRoot = stagingRoot,
            moduleDir = moduleDir,
            versionDir = versionDir,
            moduleMetadataXml = moduleMetadataXml,
            expectedVersionFiles = expectedPrimaryFileSet,
            primaryArtifacts = primaryArtifacts,
        )

        verifyPom(pomFile, expectedGroup, spec.artifactId, expectedVersion, spec.expectedPomDependencies)
        verifyGradleModuleMetadata(
            moduleFile = moduleMetadataFile,
            expectedGroup = expectedGroup,
            expectedArtifactId = spec.artifactId,
            expectedVersion = expectedVersion,
            expectedDependencies = spec.expectedModuleDependencies,
            mainJarFile = mainJarFile,
            mainJarDigests = computedArtifactDigests.getValue(mainJarFile),
            sourcesJarFile = sourcesJarFile,
            sourcesJarDigests = computedArtifactDigests.getValue(sourcesJarFile),
            javadocJarFile = javadocJarFile,
            javadocJarDigests = computedArtifactDigests.getValue(javadocJarFile),
        )
        verifyJarEntries(
            jarFile = mainJarFile,
            label = "${spec.artifactId} main JAR",
            requiredEntries = spec.requiredClassEntries,
            forbiddenSubstrings = spec.forbiddenPathSubstrings,
            allowedPackageDirs = spec.allowedPackageDirs,
            requireHtmlEntries = false,
        )
        verifyJarEntries(
            jarFile = sourcesJarFile,
            label = "${spec.artifactId} sources JAR",
            requiredEntries = spec.requiredSourceEntries,
            forbiddenSubstrings = spec.forbiddenPathSubstrings,
            allowedPackageDirs = spec.allowedPackageDirs,
            requireHtmlEntries = false,
        )
        val htmlCount =
            verifyJarEntries(
                jarFile = javadocJarFile,
                label = "${spec.artifactId} javadoc JAR",
                requiredEntries = spec.requiredJavadocEntries,
                forbiddenSubstrings = spec.forbiddenPathSubstrings,
                allowedPackageDirs = spec.allowedPackageDirs,
                requireHtmlEntries = true,
            )
        verifyJavadocJarContents(
            jarFile = javadocJarFile,
            label = "${spec.artifactId} javadoc JAR",
            requiredSubstrings = spec.requiredJavadocSubstrings,
        )

        return "Verified ${spec.artifactId}:$expectedVersion (javadocHtmlEntries=$htmlCount, javadocBytes=${javadocJarFile.length()})"
    }

    private fun verifyStagingTreeIsolation(
        stagingRoot: File,
        moduleDir: File,
        versionDir: File,
        moduleMetadataXml: File,
        expectedVersionFiles: Set<File>,
        primaryArtifacts: List<File>,
    ) {
        val allowedFiles = HashSet<File>()

        fun addWithSidecars(target: File) {
            allowedFiles += target
            for (ext in StagedPublicationDigests.CHECKSUM_EXTENSIONS) {
                allowedFiles += File(target.parentFile, "${target.name}$ext")
            }
        }

        addWithSidecars(moduleMetadataXml)
        for (target in expectedVersionFiles) {
            addWithSidecars(target)
        }
        for (artifact in primaryArtifacts) {
            val ascFile = File(artifact.parentFile, "${artifact.name}.asc")
            if (ascFile.isFile) {
                StagedPublicationDigests.verifySidecarsForFile(ascFile)
                addWithSidecars(ascFile)
            }
        }

        val allStagedFiles =
            stagingRoot
                .walkTopDown()
                .filter(File::isFile)
                .toSet()

        val unexpectedFiles = allStagedFiles - allowedFiles
        if (unexpectedFiles.isNotEmpty()) {
            val relPaths = unexpectedFiles.map { it.relativeTo(stagingRoot).invariantSeparatorsPath }.sorted()
            throw GradleException(
                "Unexpected or cross-module files found in isolated staging directory ${stagingRoot.absolutePath} " +
                    "(module=${moduleDir.name}, version=${versionDir.name}): $relPaths",
            )
        }
    }

    private fun verifyModuleMavenMetadata(
        moduleMetadataXml: File,
        expectedGroup: String,
        expectedArtifactId: String,
        expectedVersion: String,
    ) {
        with(StagedPublicationDigests) {
            val root = parseXmlDocument(moduleMetadataXml)
            checkEquals("metadata", root.tagName, "${moduleMetadataXml.name} root tag")
            checkEquals(expectedGroup, root.childText("groupId"), "${moduleMetadataXml.name} groupId")
            checkEquals(expectedArtifactId, root.childText("artifactId"), "${moduleMetadataXml.name} artifactId")

            val versioning = root.childElement("versioning")
            checkEquals(expectedVersion, versioning.childText("latest"), "${moduleMetadataXml.name} versioning.latest")
            if (!expectedVersion.endsWith("-SNAPSHOT")) {
                checkEquals(expectedVersion, versioning.childText("release"), "${moduleMetadataXml.name} versioning.release")
            }
            val versions =
                versioning
                    .childElement("versions")
                    .childElements("version")
                    .map { it.textContent.trim() }
            if (versions != listOf(expectedVersion)) {
                throw GradleException(
                    "Expected ${moduleMetadataXml.absolutePath} <versions> to be [$expectedVersion], got $versions",
                )
            }
            val lastUpdated = versioning.childText("lastUpdated")
            if (!LAST_UPDATED_REGEX.matches(lastUpdated)) {
                throw GradleException(
                    "Invalid <lastUpdated> '$lastUpdated' in ${moduleMetadataXml.absolutePath}; expected 14 digits",
                )
            }
        }
    }

    private fun verifySnapshotMavenMetadata(
        snapshotMetadataXml: File,
        expectedGroup: String,
        expectedArtifactId: String,
        expectedVersion: String,
        pomFile: File,
        moduleMetadataFile: File,
        mainJarFile: File,
        sourcesJarFile: File,
        javadocJarFile: File,
    ) {
        with(StagedPublicationDigests) {
            val root = parseXmlDocument(snapshotMetadataXml)
            checkEquals("metadata", root.tagName, "${snapshotMetadataXml.name} root tag")
            checkEquals(expectedGroup, root.childText("groupId"), "${snapshotMetadataXml.name} snapshot groupId")
            checkEquals(expectedArtifactId, root.childText("artifactId"), "${snapshotMetadataXml.name} snapshot artifactId")
            checkEquals(expectedVersion, root.childText("version"), "${snapshotMetadataXml.name} snapshot version")

            val versioning = root.childElement("versioning")
            val lastUpdated = versioning.childText("lastUpdated")
            if (!LAST_UPDATED_REGEX.matches(lastUpdated)) {
                throw GradleException(
                    "Invalid <lastUpdated> '$lastUpdated' in ${snapshotMetadataXml.absolutePath}; expected 14 digits",
                )
            }

            val snapshot = versioning.childElement("snapshot")
            val timestamp = snapshot.childText("timestamp")
            val buildNumber = snapshot.childText("buildNumber")
            if (!SNAPSHOT_TIMESTAMP_REGEX.matches(timestamp)) {
                throw GradleException(
                    "Invalid snapshot <timestamp> '$timestamp' in ${snapshotMetadataXml.absolutePath}; expected YYYYMMDD.HHMMSS",
                )
            }
            if (!BUILD_NUMBER_REGEX.matches(buildNumber)) {
                throw GradleException(
                    "Invalid snapshot <buildNumber> '$buildNumber' in ${snapshotMetadataXml.absolutePath}; expected positive integer",
                )
            }

            val baseVersion = expectedVersion.removeSuffix("-SNAPSHOT")
            val expectedSnapshotValue = "$baseVersion-$timestamp-$buildNumber"
            val snapshotVersionElements =
                versioning
                    .childElement("snapshotVersions")
                    .childElements("snapshotVersion")

            val actualNonAscFilesByKey = LinkedHashMap<Pair<String?, String>, String>()
            for (sv in snapshotVersionElements) {
                val classifier = sv.childTextOrNull("classifier")
                val extension = sv.childText("extension")
                val value = sv.childText("value")
                val updated = sv.childText("updated")

                checkEquals(
                    expectedSnapshotValue,
                    value,
                    "${snapshotMetadataXml.name} snapshotVersion($classifier, $extension) value",
                )
                if (!LAST_UPDATED_REGEX.matches(updated)) {
                    throw GradleException(
                        "Invalid snapshotVersion <updated> '$updated' in ${snapshotMetadataXml.absolutePath}; expected 14 digits",
                    )
                }

                val stagedFileName =
                    if (classifier == null) {
                        "$expectedArtifactId-$value.$extension"
                    } else {
                        "$expectedArtifactId-$value-$classifier.$extension"
                    }
                val stagedFile = File(snapshotMetadataXml.parentFile, stagedFileName)
                if (!stagedFile.isFile) {
                    throw GradleException(
                        "Snapshot metadata ${snapshotMetadataXml.absolutePath} references missing staged artifact '$stagedFileName'",
                    )
                }

                if (!extension.endsWith(".asc")) {
                    val key = classifier to extension
                    val previous = actualNonAscFilesByKey.put(key, stagedFileName)
                    if (previous != null) {
                        throw GradleException(
                            "Duplicate snapshotVersion entry for classifier=$classifier, extension=$extension in ${snapshotMetadataXml.absolutePath}",
                        )
                    }
                }
            }

            val expectedFilesByKey =
                mapOf(
                    (null to "pom") to pomFile.name,
                    (null to "module") to moduleMetadataFile.name,
                    (null to "jar") to mainJarFile.name,
                    ("sources" to "jar") to sourcesJarFile.name,
                    ("javadoc" to "jar") to javadocJarFile.name,
                )
            if (actualNonAscFilesByKey != expectedFilesByKey) {
                throw GradleException(
                    "Snapshot metadata <snapshotVersions> mismatch in ${snapshotMetadataXml.absolutePath}: " +
                        "expected $expectedFilesByKey, got $actualNonAscFilesByKey",
                )
            }
        }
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
        expectedDependencies: Set<PomDependencyCoord>,
    ) {
        with(StagedPublicationDigests) {
            val root = parseXmlDocument(pomFile)

            checkEquals(expectedGroup, root.childText("groupId"), "${pomFile.name} groupId")
            checkEquals(expectedArtifactId, root.childText("artifactId"), "${pomFile.name} artifactId")
            checkEquals(expectedVersion, root.childText("version"), "${pomFile.name} version")
            requireNonBlank(root.childText("name"), "${pomFile.name} name")
            requireNonBlank(root.childText("description"), "${pomFile.name} description")
            requireNonBlank(root.childText("url"), "${pomFile.name} url")
            requireNonBlank(root.childElement("licenses").childElement("license").childText("name"), "${pomFile.name} license")
            requireNonBlank(root.childElement("developers").childElement("developer").childText("id"), "${pomFile.name} developer")
            requireNonBlank(root.childElement("scm").childText("url"), "${pomFile.name} scm.url")

            if (root.childElementOrNull("dependencyManagement") != null) {
                throw GradleException("Unexpected <dependencyManagement> section in ${pomFile.name}")
            }

            val depsNode = root.childElementOrNull("dependencies")
            val actualDepsList =
                depsNode
                    ?.childElements("dependency")
                    ?.map { dep ->
                        PomDependencyCoord(
                            groupId = dep.childText("groupId"),
                            artifactId = dep.childText("artifactId"),
                            version = dep.childText("version"),
                            scope = dep.childTextOrNull("scope") ?: "compile",
                        )
                    }.orEmpty()

            val actualDepsSet = actualDepsList.toSet()
            if (actualDepsList.size != actualDepsSet.size) {
                throw GradleException("Duplicate dependencies in ${pomFile.name}: $actualDepsList")
            }
            if (actualDepsSet != expectedDependencies) {
                val unexpected = actualDepsSet - expectedDependencies
                val missing = expectedDependencies - actualDepsSet
                throw GradleException(
                    "POM dependency set mismatch in ${pomFile.name}: " +
                        "unexpected=$unexpected, missing=$missing, actual=$actualDepsList",
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyGradleModuleMetadata(
        moduleFile: File,
        expectedGroup: String,
        expectedArtifactId: String,
        expectedVersion: String,
        expectedDependencies: Set<String>,
        mainJarFile: File,
        mainJarDigests: StagedPublicationDigests.ComputedDigests,
        sourcesJarFile: File,
        sourcesJarDigests: StagedPublicationDigests.ComputedDigests,
        javadocJarFile: File,
        javadocJarDigests: StagedPublicationDigests.ComputedDigests,
    ) {
        val parsed =
            try {
                JsonSlurper().parse(moduleFile) as? Map<String, Any?>
            } catch (ex: Exception) {
                throw GradleException("Malformed JSON in ${moduleFile.absolutePath}: ${ex.message}", ex)
            } ?: throw GradleException("Invalid JSON object in ${moduleFile.absolutePath}")

        checkEquals("1.1", parsed["formatVersion"]?.toString(), "${moduleFile.name} formatVersion")

        val component =
            parsed["component"] as? Map<String, Any?>
                ?: throw GradleException("Missing 'component' object in ${moduleFile.name}")
        checkEquals(expectedGroup, component["group"]?.toString(), "${moduleFile.name} component.group")
        checkEquals(expectedArtifactId, component["module"]?.toString(), "${moduleFile.name} component.module")
        checkEquals(expectedVersion, component["version"]?.toString(), "${moduleFile.name} component.version")
        val componentAttributes =
            component["attributes"] as? Map<String, Any?>
                ?: throw GradleException("Missing 'component.attributes' in ${moduleFile.name}")
        val expectedStatus = if (expectedVersion.endsWith("-SNAPSHOT")) "integration" else "release"
        checkEquals(
            expectedStatus,
            componentAttributes["org.gradle.status"]?.toString(),
            "${moduleFile.name} component.attributes['org.gradle.status']",
        )

        val variants =
            parsed["variants"] as? List<Map<String, Any?>>
                ?: throw GradleException("Missing 'variants' array in ${moduleFile.absolutePath}")
        val variantByName = variants.associateBy { it["name"] as? String ?: "" }
        if (variants.size != variantByName.size) {
            throw GradleException("Duplicate variant names in ${moduleFile.name}: ${variants.map { it["name"] }}")
        }

        val expectedVariantNames = setOf("apiElements", "runtimeElements", "sourcesElements", "javadocElements")
        if (variantByName.keys != expectedVariantNames) {
            throw GradleException(
                "Unexpected variants in ${moduleFile.name}: expected $expectedVariantNames, got ${variantByName.keys}",
            )
        }

        data class VariantSpec(
            val name: String,
            val expectedAttributes: Map<String, String>,
            val expectedDependencies: Set<String>,
            val expectedFileName: String,
            val targetFile: File,
            val targetDigests: StagedPublicationDigests.ComputedDigests,
            val minByteSize: Long,
        )

        val variantSpecs =
            listOf(
                VariantSpec(
                    name = "apiElements",
                    expectedAttributes =
                        mapOf(
                            "org.gradle.category" to "library",
                            "org.gradle.libraryelements" to "jar",
                            "org.gradle.usage" to "java-api",
                        ),
                    expectedDependencies = expectedDependencies,
                    expectedFileName = "$expectedArtifactId-$expectedVersion.jar",
                    targetFile = mainJarFile,
                    targetDigests = mainJarDigests,
                    minByteSize = 1L,
                ),
                VariantSpec(
                    name = "runtimeElements",
                    expectedAttributes =
                        mapOf(
                            "org.gradle.category" to "library",
                            "org.gradle.libraryelements" to "jar",
                            "org.gradle.usage" to "java-runtime",
                        ),
                    expectedDependencies = expectedDependencies,
                    expectedFileName = "$expectedArtifactId-$expectedVersion.jar",
                    targetFile = mainJarFile,
                    targetDigests = mainJarDigests,
                    minByteSize = 1L,
                ),
                VariantSpec(
                    name = "sourcesElements",
                    expectedAttributes =
                        mapOf(
                            "org.gradle.category" to "documentation",
                            "org.gradle.docstype" to "sources",
                        ),
                    expectedDependencies = emptySet(),
                    expectedFileName = "$expectedArtifactId-$expectedVersion-sources.jar",
                    targetFile = sourcesJarFile,
                    targetDigests = sourcesJarDigests,
                    minByteSize = 1L,
                ),
                VariantSpec(
                    name = "javadocElements",
                    expectedAttributes =
                        mapOf(
                            "org.gradle.category" to "documentation",
                            "org.gradle.docstype" to "javadoc",
                        ),
                    expectedDependencies = emptySet(),
                    expectedFileName = "$expectedArtifactId-$expectedVersion-javadoc.jar",
                    targetFile = javadocJarFile,
                    targetDigests = javadocJarDigests,
                    minByteSize = 1025L,
                ),
            )

        for (vSpec in variantSpecs) {
            val variant = variantByName.getValue(vSpec.name)
            val attributes =
                variant["attributes"] as? Map<String, Any?>
                    ?: throw GradleException("Missing attributes on ${vSpec.name} in ${moduleFile.name}")
            for ((attrKey, expectedAttrVal) in vSpec.expectedAttributes) {
                checkEquals(
                    expectedAttrVal,
                    attributes[attrKey]?.toString(),
                    "${moduleFile.name} ${vSpec.name} attribute '$attrKey'",
                )
            }

            val dependencyConstraints = variant["dependencyConstraints"] as? List<*>
            if (!dependencyConstraints.isNullOrEmpty()) {
                throw GradleException(
                    "Unexpected dependencyConstraints on ${vSpec.name} in ${moduleFile.name}: $dependencyConstraints",
                )
            }

            val rawDeps = (variant["dependencies"] as? List<Map<String, Any?>>).orEmpty()
            val actualDepsList =
                rawDeps.map { dep ->
                    val depGroup =
                        dep["group"] as? String
                            ?: throw GradleException("Missing dependency group on ${vSpec.name} in ${moduleFile.name}: $dep")
                    val depModule =
                        dep["module"] as? String
                            ?: throw GradleException("Missing dependency module on ${vSpec.name} in ${moduleFile.name}: $dep")
                    val versionObj =
                        dep["version"] as? Map<String, Any?>
                            ?: throw GradleException("Missing dependency version object on ${vSpec.name} in ${moduleFile.name}: $dep")
                    val requiresVersion =
                        versionObj["requires"] as? String
                            ?: throw GradleException("Missing dependency version.requires on ${vSpec.name} in ${moduleFile.name}: $dep")
                    if (versionObj.keys != setOf("requires")) {
                        throw GradleException(
                            "Unexpected version constraint keys on ${vSpec.name} in ${moduleFile.name}: $versionObj",
                        )
                    }
                    "$depGroup:$depModule:$requiresVersion"
                }
            val actualDepsSet = actualDepsList.toSet()
            if (actualDepsList.size != actualDepsSet.size) {
                throw GradleException(
                    "Duplicate dependencies on ${vSpec.name} in ${moduleFile.name}: $actualDepsList",
                )
            }
            if (actualDepsSet != vSpec.expectedDependencies) {
                val unexpected = actualDepsSet - vSpec.expectedDependencies
                val missing = vSpec.expectedDependencies - actualDepsSet
                throw GradleException(
                    "Variant '${vSpec.name}' dependency set mismatch in ${moduleFile.name}: " +
                        "unexpected=$unexpected, missing=$missing, actual=$actualDepsList",
                )
            }

            val files =
                variant["files"] as? List<Map<String, Any?>>
                    ?: throw GradleException("Missing files array on ${vSpec.name} in ${moduleFile.name}")
            if (files.size != 1) {
                throw GradleException(
                    "Expected exactly 1 file entry on ${vSpec.name} in ${moduleFile.name}, found ${files.size}",
                )
            }
            val fileEntry = files.single()
            checkEquals(vSpec.expectedFileName, fileEntry["name"]?.toString(), "${moduleFile.name} ${vSpec.name} file.name")
            checkEquals(vSpec.expectedFileName, fileEntry["url"]?.toString(), "${moduleFile.name} ${vSpec.name} file.url")

            val recordedSize = (fileEntry["size"] as? Number)?.toLong() ?: -1L
            val actualSize = vSpec.targetFile.length()
            if (recordedSize < vSpec.minByteSize || recordedSize != actualSize) {
                throw GradleException(
                    "Unexpected ${vSpec.name} file size in ${moduleFile.name}: recorded=$recordedSize, actual=$actualSize",
                )
            }

            for ((hashKey, hexLen) in MODULE_HASH_SPECS) {
                val recordedHash = fileEntry[hashKey]?.toString() ?: ""
                if (!StagedPublicationDigests.isLowercaseHex(recordedHash, hexLen)) {
                    throw GradleException(
                        "Invalid ${vSpec.name} $hashKey format in ${moduleFile.name}: expected $hexLen lowercase hex chars, got '$recordedHash'",
                    )
                }
                val expectedHash = vSpec.targetDigests.byModuleHashKey(hashKey)
                if (recordedHash != expectedHash) {
                    throw GradleException(
                        "Variant '${vSpec.name}' $hashKey mismatch in ${moduleFile.name}: expected $expectedHash, got $recordedHash",
                    )
                }
            }
        }
    }

    private fun verifyJarEntries(
        jarFile: File,
        label: String,
        requiredEntries: Set<String>,
        forbiddenSubstrings: Set<String>,
        allowedPackageDirs: Set<String>?,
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
            val fileEntryNames = entries.filterNot { it.isDirectory }.map { it.name }.toSet()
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
            if (allowedPackageDirs != null) {
                val unexpected =
                    if (requireHtmlEntries) {
                        fileEntryNames.filter {
                            (it.startsWith("technology/") || it.startsWith("kotlinx/")) &&
                                it.substringBeforeLast('/', "") !in allowedPackageDirs
                        }
                    } else {
                        fileEntryNames.filterNot {
                            it.startsWith("META-INF/") || it.substringBeforeLast('/', "") in allowedPackageDirs
                        }
                    }
                if (unexpected.isNotEmpty()) {
                    throw GradleException("Unexpected package entries in $label: $unexpected")
                }
            }
            return htmlEntries.size
        }
    }

    private fun verifyJavadocJarContents(
        jarFile: File,
        label: String,
        requiredSubstrings: Map<String, Set<String>>,
    ) {
        JarFile(jarFile).use { jar ->
            val indexHtml = readJarEntryText(jar, "index.html", label)
            verifyNonEmptyJavadocBlock(indexHtml, "index.html", label)

            val packageSummaryEntries =
                jar
                    .entries()
                    .asSequence()
                    .filter { !it.isDirectory && it.name.endsWith("/package-summary.html") }
                    .map { it.name }
                    .sorted()
                    .toList()
            if (packageSummaryEntries.isEmpty()) {
                throw GradleException("Expected at least one package-summary.html in $label (${jarFile.name})")
            }
            for (summaryEntry in packageSummaryEntries) {
                val summaryHtml = readJarEntryText(jar, summaryEntry, label)
                verifyNonEmptyJavadocBlock(summaryHtml, summaryEntry, label)
            }

            for ((entryName, expectedSnippets) in requiredSubstrings) {
                val content = readJarEntryText(jar, entryName, label)
                for (snippet in expectedSnippets) {
                    if (!content.contains(snippet)) {
                        throw GradleException("Missing expected content '$snippet' in $entryName of $label (${jarFile.name})")
                    }
                }
            }
        }

        val brokenLinks = findBrokenRelativeLinksInJar(jarFile, IGNORED_JAVADOC_TEMPLATE_LINKS)
        if (brokenLinks.isNotEmpty()) {
            val sample = brokenLinks.take(20).joinToString(separator = "\n  - ")
            throw GradleException(
                "Found ${brokenLinks.size} broken relative link(s) in $label (${jarFile.name}):\n  - $sample",
            )
        }
    }

    private fun readJarEntryText(
        jar: JarFile,
        entryName: String,
        label: String,
    ): String {
        val entry =
            jar.getJarEntry(entryName)
                ?: throw GradleException("Missing required entry '$entryName' in $label (${jar.name})")
        return jar.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun verifyAggregatedDokkaHtml(htmlRoot: File): String {
        val rootIndex = htmlRoot.resolve("index.html")
        val coreIndex = htmlRoot.resolve("kotlinx-cbor/index.html")
        val dslIndex = htmlRoot.resolve("kotlinx-cbor-dsl/index.html")
        val cardanoIndex = htmlRoot.resolve("kotlinx-cbor-cardano/index.html")
        val cardanoDslIndex = htmlRoot.resolve("kotlinx-cbor-cardano-dsl/index.html")
        requireFile(rootIndex, "Root Dokka index.html")
        requireFile(coreIndex, "Core module Dokka index.html")
        requireFile(dslIndex, "DSL module Dokka index.html")
        requireFile(cardanoIndex, "Cardano module Dokka index.html")
        requireFile(cardanoDslIndex, "Cardano DSL module Dokka index.html")

        val rootIndexHtml = rootIndex.readText()
        if (rootIndexHtml.contains("kotlinx-cbor-root")) {
            throw GradleException(
                "Root Dokka index.html leaked 'kotlinx-cbor-root' instead of clean module name 'kotlinx-cbor'",
            )
        }
        if (!rootIndexHtml.contains("RFC 8949")) {
            throw GradleException(
                "Root Dokka index.html is missing rendered root overview documentation from docs/dokka-root.md",
            )
        }
        if (!coreIndex.readText().contains("RFC 8949")) {
            throw GradleException(
                "Core module Dokka index.html is missing rendered module overview documentation from kotlinx-cbor/Module.md",
            )
        }
        if (!dslIndex.readText().contains("DSL")) {
            throw GradleException(
                "DSL module Dokka index.html is missing rendered module overview documentation from kotlinx-cbor-dsl/Module.md",
            )
        }
        if (!cardanoIndex.readText().contains("Cardano")) {
            throw GradleException(
                "Cardano module Dokka index.html is missing rendered module overview documentation from kotlinx-cbor-cardano/Module.md",
            )
        }
        if (!cardanoDslIndex.readText().contains("Cardano")) {
            throw GradleException(
                "Cardano DSL module Dokka index.html is missing rendered module overview documentation from kotlinx-cbor-cardano-dsl/Module.md",
            )
        }

        val coreCborPage =
            htmlRoot.resolve(
                "kotlinx-cbor/technology.westberg.kotlinx.cbor/-cbor/index.html",
            )
        requireFile(coreCborPage, "Cbor Dokka HTML page")
        if (!coreCborPage.readText().contains("https://github.com/AndrewWestberg/kotlinx-cbor/tree/master/kotlinx-cbor/src/main/kotlin/")) {
            throw GradleException("Missing GitHub sourceLink on ${coreCborPage.absolutePath}")
        }

        val coreChannelPage =
            htmlRoot.resolve(
                "kotlinx-cbor/technology.westberg.kotlinx.cbor/-cbor-channel/index.html",
            )
        requireFile(coreChannelPage, "CborChannel Dokka HTML page")
        if (!coreChannelPage.readText().contains("https://kotlinlang.org/api/kotlinx.coroutines/")) {
            throw GradleException("Missing kotlinx.coroutines externalDocumentationLink on ${coreChannelPage.absolutePath}")
        }

        val keepRawPage =
            htmlRoot.resolve(
                "kotlinx-cbor-cardano/technology.westberg.kotlinx.cbor.cardano/-keep-raw/index.html",
            )
        requireFile(keepRawPage, "KeepRaw Dokka HTML page")
        if (!keepRawPage.readText().contains("https://github.com/AndrewWestberg/kotlinx-cbor/tree/master/kotlinx-cbor-cardano/src/main/kotlin/")) {
            throw GradleException("Missing GitHub sourceLink on ${keepRawPage.absolutePath}")
        }

        val keepRawOfPage =
            htmlRoot.resolve(
                "kotlinx-cbor-cardano/technology.westberg.kotlinx.cbor.cardano/-keep-raw/-companion/of.html",
            )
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
                "kotlinx-cbor-cardano/technology.westberg.kotlinx.cbor.cardano.ledger/" +
                    "-cardano-transaction-reader/decode-block-transactions.html",
            )
        requireFile(decodeBlockTxPage, "CardanoTransactionReader.decodeBlockTransactions Dokka HTML page")
        assertCrossModuleLink(
            sourcePage = decodeBlockTxPage,
            htmlRoot = htmlRoot,
            targetModuleDirName = "kotlinx-cbor",
            expectedHrefFragment = "-cbor-decoder-config/",
            description = "CardanoTransactionReader.decodeBlockTransactions -> CborDecoderConfig",
        )

        val dslMapBuilderPage =
            htmlRoot.resolve(
                "kotlinx-cbor-dsl/technology.westberg.kotlinx.cbor.dsl/-cbor-map-builder/index.html",
            )
        requireFile(dslMapBuilderPage, "CborMapBuilder Dokka HTML page")
        if (!dslMapBuilderPage.readText().contains("https://github.com/AndrewWestberg/kotlinx-cbor/tree/master/kotlinx-cbor-dsl/src/main/kotlin/")) {
            throw GradleException("Missing GitHub sourceLink on ${dslMapBuilderPage.absolutePath}")
        }

        val cardanoDslTxBuilderPage =
            htmlRoot.resolve(
                "kotlinx-cbor-cardano-dsl/technology.westberg.kotlinx.cbor.cardano.dsl/-cardano-tx-body-builder/index.html",
            )
        requireFile(cardanoDslTxBuilderPage, "CardanoTxBodyBuilder Dokka HTML page")
        if (!cardanoDslTxBuilderPage.readText().contains("https://github.com/AndrewWestberg/kotlinx-cbor/tree/master/kotlinx-cbor-cardano-dsl/src/main/kotlin/")) {
            throw GradleException("Missing GitHub sourceLink on ${cardanoDslTxBuilderPage.absolutePath}")
        }

        val htmlFiles =
            htmlRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "html" }
                .toList()
        if (htmlFiles.isEmpty()) {
            throw GradleException("Expected generated HTML files under ${htmlRoot.absolutePath}")
        }

        val forbiddenHtmlPaths =
            htmlFiles
                .map { it.relativeTo(htmlRoot).invariantSeparatorsPath }
                .filter { relPath ->
                    FORBIDDEN_DOKKA_HTML_PATH_SUBSTRINGS.any { forbidden ->
                        relPath.contains(forbidden, ignoreCase = true)
                    }
                }
        if (forbiddenHtmlPaths.isNotEmpty()) {
            throw GradleException(
                "Forbidden paths found in aggregated Dokka HTML: ${forbiddenHtmlPaths.take(20)}",
            )
        }

        val brokenHtmlLinks = findBrokenRelativeLinksInDirectory(htmlRoot, IGNORED_DOKKA_HTML_INHERITED_JDK_LINKS)
        if (brokenHtmlLinks.isNotEmpty()) {
            val sample = brokenHtmlLinks.take(20).joinToString(separator = "\n  - ")
            throw GradleException(
                "Found ${brokenHtmlLinks.size} broken relative link(s) in aggregated Dokka HTML:\n  - $sample",
            )
        }

        return "Verified aggregated Dokka HTML (${htmlFiles.size} HTML pages) with module docs, source/external links, and zero broken links"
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

    companion object {
        private val LAST_UPDATED_REGEX = Regex("""^\d{14}$""")
        private val SNAPSHOT_TIMESTAMP_REGEX = Regex("""^\d{8}\.\d{6}$""")
        private val BUILD_NUMBER_REGEX = Regex("""^[1-9]\d*$""")
        private val ABI_TYPE_REGEX =
            Regex(
                """^public\s+(?:final\s+|abstract\s+|open\s+|sealed\s+|interface\s+|annotation\s+)*(?:class|interface)\s+([^\s:]+)""",
                RegexOption.MULTILINE,
            )
        private val HTML_HREF_REGEX = Regex("""<a\b[^>]*\bhref=(?:"([^"]+)"|'([^']+)'|([^\s>]+))""")
        private val JAVADOC_BLOCK_REGEX = Regex("""<div class="block">(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
        private val MODULE_HASH_SPECS =
            listOf(
                "sha512" to 128,
                "sha256" to 64,
                "sha1" to 40,
                "md5" to 32,
            )
        private val FORBIDDEN_DOKKA_HTML_PATH_SUBSTRINGS =
            setOf("benchmark", "trusted-slice", "TrustedSlice", "ouroboros")

        // Upstream Dokka 2.3.0 dokka-javadoc template navbar links emitted without target files.
        internal val IGNORED_JAVADOC_TEMPLATE_LINKS: Set<String> =
            setOf("overview-tree.html", "package-summary.html", "index-files/package-summary.html", "package-tree.html")

        // Upstream Dokka 2.3.0 HTML bug linking inherited java.util.Comparator.thenComparing type parameter U locally.
        internal val IGNORED_DOKKA_HTML_INHERITED_JDK_LINKS: Set<String> =
            setOf("then-comparing.html")

        internal fun extractRequiredJavadocEntriesFromAbi(abiText: String): Set<String> {
            val required = LinkedHashSet<String>()
            val packages = LinkedHashSet<String>()
            for (match in ABI_TYPE_REGEX.findAll(abiText)) {
                val internalName = match.groupValues[1]
                if (internalName.endsWith("\$Companion") || internalName.endsWith("\$DefaultImpls")) {
                    continue
                }
                val pkgDir = internalName.substringBeforeLast('/', "")
                if (pkgDir.isNotEmpty()) {
                    packages += pkgDir
                }
                required += "${internalName.replace('$', '.')}.html"
            }
            for (pkgDir in packages) {
                required += "$pkgDir/package-summary.html"
            }
            return required
        }

        internal fun verifyNonEmptyJavadocBlock(
            html: String,
            entryName: String,
            label: String,
        ) {
            val blockMatch =
                JAVADOC_BLOCK_REGEX.find(html)
                    ?: throw GradleException("Missing <div class=\"block\"> documentation section in $entryName of $label")
            val strippedText = blockMatch.groupValues[1].replace(Regex("<[^>]+>"), "").trim()
            if (strippedText.isEmpty()) {
                throw GradleException("Empty module/package documentation block in $entryName of $label")
            }
        }

        internal fun findBrokenRelativeLinksInDirectory(
            rootDir: File,
            ignoredTargets: Set<String> = emptySet(),
        ): List<String> {
            val canonicalRoot = rootDir.canonicalFile
            val broken = mutableListOf<String>()
            val htmlFiles =
                canonicalRoot
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "html" }
                    .sortedBy { it.invariantSeparatorsPath }
                    .toList()
            for (htmlFile in htmlFiles) {
                val sourceRel = htmlFile.relativeTo(canonicalRoot).invariantSeparatorsPath
                val content = htmlFile.readText()
                for (rawHref in extractHrefs(content)) {
                    val cleanHref = sanitizeRelativeHref(rawHref) ?: continue
                    if (cleanHref in ignoredTargets || cleanHref.substringAfterLast('/') in ignoredTargets) continue
                    val target = htmlFile.parentFile.resolve(cleanHref).canonicalFile
                    val insideRoot =
                        target == canonicalRoot ||
                            target.path.startsWith(canonicalRoot.path + File.separator)
                    if (!insideRoot || !target.exists()) {
                        broken += "$sourceRel -> $rawHref"
                    }
                }
            }
            return broken
        }

        internal fun findBrokenRelativeLinksInJar(
            jarFile: File,
            ignoredTargets: Set<String> = IGNORED_JAVADOC_TEMPLATE_LINKS,
        ): List<String> {
            val broken = mutableListOf<String>()
            JarFile(jarFile).use { jar ->
                val entries = jar.entries().asSequence().filterNot { it.isDirectory }.toList()
                val allEntryNames = entries.map { it.name }.toHashSet()
                val htmlEntries = entries.filter { it.name.endsWith(".html") }.sortedBy { it.name }
                for (entry in htmlEntries) {
                    val content = jar.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                    val parentDir = entry.name.substringBeforeLast('/', "")
                    for (rawHref in extractHrefs(content)) {
                        val cleanHref = sanitizeRelativeHref(rawHref) ?: continue
                        val resolved = normalizeRelativeEntryPath(parentDir, cleanHref)
                        if (resolved == null) {
                            broken += "${entry.name} -> $rawHref"
                            continue
                        }
                        if (resolved in ignoredTargets || resolved.substringAfterLast('/') == "package-tree.html") {
                            continue
                        }
                        if (resolved !in allEntryNames) {
                            broken += "${entry.name} -> $rawHref (resolved: $resolved)"
                        }
                    }
                }
            }
            return broken
        }

        private fun extractHrefs(html: String): Sequence<String> =
            HTML_HREF_REGEX
                .findAll(html)
                .map { match ->
                    match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } }
                }

        private fun sanitizeRelativeHref(rawHref: String): String? {
            val trimmed = rawHref.trim()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("#") ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("mailto:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true) ||
                trimmed.startsWith("//")
            ) {
                return null
            }
            val clean = trimmed.substringBefore('#').substringBefore('?')
            return clean.takeIf(String::isNotEmpty)
        }

        private fun normalizeRelativeEntryPath(
            parentDir: String,
            relativeHref: String,
        ): String? {
            val combined = if (parentDir.isEmpty()) relativeHref else "$parentDir/$relativeHref"
            val stack = ArrayDeque<String>()
            for (segment in combined.split('/')) {
                when (segment) {
                    "", "." -> continue
                    ".." -> if (stack.isEmpty()) return null else stack.removeLast()
                    else -> stack.addLast(segment)
                }
            }
            return stack.joinToString("/")
        }
    }
}
