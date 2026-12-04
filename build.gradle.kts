import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.plugins.signing.SigningExtension
import org.gradle.testing.base.TestingExtension
import org.jetbrains.dokka.gradle.DokkaExtension
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier
import org.jetbrains.dokka.gradle.engine.plugins.DokkaHtmlPluginParameters
import org.jetbrains.dokka.gradle.tasks.DokkaGeneratePublicationTask
import org.jetbrains.kotlin.gradle.dsl.ExplicitApiMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.BinariesSource
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask
import java.time.Duration

plugins {
    id("base")
    id(Dependencies.VersionsPlugin.ID) version Versions.GRADLE_VERSIONS_PLUGIN
    id(Dependencies.KtlintPlugin.ID) version Versions.KTLINT_PLUGIN
    id(Dependencies.DokkaPlugin.ID) version Versions.DOKKA_PLUGIN
    id(Dependencies.DokkaPlugin.JAVADOC_ID) version Versions.DOKKA_PLUGIN apply false
    kotlin(Dependencies.KotlinPlugin.JVM_ID) version Versions.KOTLIN_PLUGIN apply false
    id(Dependencies.MavenPublishPlugin.ID) version Versions.MAVEN_PUBLISH_PLUGIN apply false
}

val repoRootDir =
    layout.projectDirectory.asFile.absoluteFile
        .normalize()
val ktlintStagedDirProvider = providers.gradleProperty("ktlintStagedDir")
val ktlintStagedTargetsFileProvider = providers.gradleProperty("ktlintStagedTargetsFile")
val stagedRootDir =
    ktlintStagedDirProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            val resolved = baseFile.absoluteFile.normalize()
            require(resolved.isDirectory) {
                "Missing ktlintStagedDir directory: ${resolved.absolutePath}"
            }
            resolved
        }
val stagedTargetsFile: File? =
    ktlintStagedTargetsFileProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            baseFile.absoluteFile.normalize()
        }

allprojects {
    group = "technology.westberg"
    version = Versions.PROJECT

    val internalKtlintGitFilter = providers.gradleProperty("internalKtlintGitFilter")
    val stagedDirProp = ktlintStagedDirProvider
    val stagedTargetsProp = ktlintStagedTargetsFileProvider
    val stagedDir = stagedRootDir
    val rootDirFile = repoRootDir
    val targetsFile = stagedTargetsFile
    val isFilteredKtlintRun =
        internalKtlintGitFilter.isPresent ||
            stagedDirProp.isPresent ||
            stagedTargetsProp.isPresent
    tasks.withType<BaseKtLintCheckTask>().configureEach {
        inputs.property("internalKtlintGitFilter", internalKtlintGitFilter).optional(true)
        inputs.property("ktlintStagedDir", stagedDirProp).optional(true)
        inputs.property("ktlintStagedTargetsFile", stagedTargetsProp).optional(true)
        if (stagedDir != null) {
            inputs.files(
                fileTree(stagedDir) {
                    include(".editorconfig", "**/.editorconfig")
                },
            )
        }
        outputs.upToDateWhen { !isFilteredKtlintRun }
        if (isFilteredKtlintRun) {
            doFirst {
                outputs.files.files
                    .filter { it.name.endsWith("_errors.bin") }
                    .forEach(File::delete)
            }
        }
    }

    tasks.withType<KtLintCheckTask>().configureEach {
        if (targetsFile != null) {
            val matchRoot = stagedDir ?: rootDirFile
            val stagedTargetsPath = targetsFile
            setIncludes(mutableListOf())
            include { element ->
                if (element.isDirectory) {
                    true
                } else {
                    val relPath =
                        element.file.absoluteFile
                            .normalize()
                            .relativeToOrNull(matchRoot)
                            ?.invariantSeparatorsPath
                    if (relPath == null || (!relPath.endsWith(".kt") && !relPath.endsWith(".kts"))) {
                        false
                    } else {
                        require(stagedTargetsPath.isFile) {
                            "Missing ktlintStagedTargetsFile: ${stagedTargetsPath.absolutePath}"
                        }
                        val targetPaths =
                            stagedTargetsPath
                                .readBytes()
                                .toString(Charsets.UTF_8)
                                .split('\u0000')
                                .map { it.replace('\\', '/').removePrefix("./").trimStart('/') }
                                .filter(String::isNotEmpty)
                                .toHashSet()
                        "*" in targetPaths || relPath in targetPaths
                    }
                }
            }
        }
        onlyIf { task -> !(task as BaseKtLintCheckTask).source.isEmpty }
    }

    val sourceSetReportTaskPattern = Regex("^ktlint(.+SourceSet)(Check|Format)$")
    tasks.withType<GenerateReportsTask>().configureEach {
        val lintTaskName =
            when {
                name == "ktlintKotlinScriptCheck" -> {
                    "runKtlintCheckOverKotlinScripts"
                }

                name == "ktlintKotlinScriptFormat" -> {
                    "runKtlintFormatOverKotlinScripts"
                }

                else -> {
                    sourceSetReportTaskPattern.matchEntire(name)?.let { match ->
                        val (sourceSetTarget, lintType) = match.destructured
                        "runKtlint${lintType}Over$sourceSetTarget"
                    }
                }
            }
        if (lintTaskName != null) {
            val lintSource = files(tasks.named<BaseKtLintCheckTask>(lintTaskName).map { it.source })
            onlyIf { !lintSource.isEmpty }
        }
    }
}

ktlint {
    version.set(Versions.KTLINT)
}

if (stagedRootDir != null) {
    val stagedDir = stagedRootDir
    tasks.named<KtLintCheckTask>("runKtlintCheckOverKotlinScripts") {
        setSource(
            fileTree(stagedDir) {
                include("*.kts")
            },
        )
    }
}

val pathEnvProvider = providers.environmentVariable("PATH")
val shellcheckIdentityProvider =
    providers.of(CheckScriptsAndWorkflowsTask.ShellcheckIdentityValueSource::class) {
        parameters.pathEnv.set(pathEnvProvider)
    }
val requireShellcheckProvider =
    providers
        .gradleProperty("requireShellcheck")
        .map { raw -> raw.trim().ifEmpty { "true" }.toBooleanStrictOrNull() ?: true }
        .orElse(false)

val checkLineEndings =
    tasks.register<CheckLineEndingsTask>("checkLineEndings") {
        val stagedDir = stagedRootDir
        val rootDir = repoRootDir
        val providerFactory = providers
        val isStagedLineEndingsCheck = stagedDir != null
        val baseDirectory =
            if (stagedDir != null) {
                objects.directoryProperty().fileValue(stagedDir).get()
            } else {
                layout.projectDirectory
            }
        val useGitDiscovery =
            !isStagedLineEndingsCheck &&
                InstallGitHookTask.resolveCommonGitDir(rootDir) != null
        val resolvedPaths =
            providerFactory.of(CheckLineEndingsTask.PathDiscoveryValueSource::class) {
                parameters.rootDirectory.set(baseDirectory)
                parameters.useGit.set(useGitDiscovery)
            }
        group = "verification"
        description = "Checks tracked text files for LF/CRLF line endings, trailing whitespace, and final newlines."
        rootDirectory.set(baseDirectory)
        reportFile.set(layout.buildDirectory.file("reports/line-endings/checkLineEndings.txt"))
        outputs.cacheIf { !isStagedLineEndingsCheck }
        outputs.upToDateWhen { !isStagedLineEndingsCheck }
        sourceFiles.from(resolvedPaths.map(CheckLineEndingsTask.ResolvedPaths::sourceFiles))
        crlfFiles.from(resolvedPaths.map(CheckLineEndingsTask.ResolvedPaths::crlfFiles))
    }

val checkScriptsAndWorkflows =
    tasks.register<CheckScriptsAndWorkflowsTask>("checkScriptsAndWorkflows") {
        val stagedDir = stagedRootDir
        val rootDir = repoRootDir
        val providerFactory = providers
        val isStagedScriptsCheck = stagedDir != null
        val baseDirectory =
            if (stagedDir != null) {
                objects.directoryProperty().fileValue(stagedDir).get()
            } else {
                layout.projectDirectory
            }
        val useGitDiscovery =
            !isStagedScriptsCheck &&
                InstallGitHookTask.resolveCommonGitDir(rootDir) != null
        val resolvedTargets =
            providerFactory.of(CheckScriptsAndWorkflowsTask.TargetDiscoveryValueSource::class) {
                parameters.rootDirectory.set(baseDirectory)
                parameters.useGit.set(useGitDiscovery)
            }
        group = "verification"
        description =
            "Validates shell scripts (bash -n, sh -n, shellcheck) and .github YAML workflows and Dependabot config."
        rootDirectory.set(baseDirectory)
        environmentPath.set(pathEnvProvider)
        shellcheckIdentity.set(shellcheckIdentityProvider)
        requireShellcheck.set(requireShellcheckProvider)
        reportFile.set(layout.buildDirectory.file("reports/scripts-and-workflows/checkScriptsAndWorkflows.txt"))
        outputs.cacheIf { !isStagedScriptsCheck }
        outputs.upToDateWhen { !isStagedScriptsCheck }
        bashScripts.from(resolvedTargets.map(CheckScriptsAndWorkflowsTask.ResolvedTargets::bashScripts))
        posixScripts.from(resolvedTargets.map(CheckScriptsAndWorkflowsTask.ResolvedTargets::posixScripts))
        workflowFiles.from(resolvedTargets.map(CheckScriptsAndWorkflowsTask.ResolvedTargets::workflowFiles))
        dependabotFiles.from(resolvedTargets.map(CheckScriptsAndWorkflowsTask.ResolvedTargets::dependabotFiles))
        otherGithubYamlFiles.from(
            resolvedTargets.map(CheckScriptsAndWorkflowsTask.ResolvedTargets::otherGithubYamlFiles),
        )
    }

val expectedOnboardingReadmePaths =
    listOf(
        "README.md",
        "kotlinx-cbor/README.md",
        "kotlinx-cbor-dsl/README.md",
        "kotlinx-cbor-cardano/README.md",
        "kotlinx-cbor-cardano-dsl/README.md",
    )

val verifyReadmeSamples =
    tasks.register<VerifyReadmeSamplesTask>("verifyReadmeSamples") {
        group = "verification"
        description = "Verifies that all README.md onboarding guides and tagged code snippets match compiled samples."
        rootDirectory.set(layout.projectDirectory)
        expectedReadmePaths.set(expectedOnboardingReadmePaths)
        expectedProjectVersion.set(Versions.PROJECT)
        readmeFiles.from(expectedOnboardingReadmePaths.map { layout.projectDirectory.file(it) })
        sampleFiles.from(
            subprojects.map { subproject ->
                subproject.fileTree("src/samples") {
                    include("**/*.kt", "**/*.java")
                }
            },
        )
        reportFile.set(layout.buildDirectory.file("reports/samples/verifyReadmeSamples.txt"))
    }

tasks.named("ktlintCheck") {
    dependsOn(checkLineEndings)
    dependsOn(checkScriptsAndWorkflows)
}

tasks.named("check") {
    dependsOn(checkLineEndings)
    dependsOn(checkScriptsAndWorkflows)
    dependsOn(verifyReadmeSamples)
    dependsOn(
        subprojects.map { subproject ->
            "${subproject.path}:packagingTest"
        },
    )
    dependsOn(
        subprojects.map { subproject ->
            "${subproject.path}:runSamples"
        },
    )
}

tasks.named("addKtlintCheckGitPreCommitHook") {
    enabled = false
}

val installKtlintGitPreCommitHook =
    tasks.register<InstallGitHookTask>("installKtlintGitPreCommitHook") {
        val targetGitPreCommitHook = InstallGitHookTask.resolveTargetHook(repoRootDir, providers)
        group = "verification"
        description = "Installs the tracked ktlint Git pre-commit hook."
        hookScript.set(layout.projectDirectory.file("scripts/git-pre-commit.sh"))
        rootDirectory.set(layout.projectDirectory)
        environmentPath.set(pathEnvProvider)
        shellcheckIdentity.set(shellcheckIdentityProvider)
        if (targetGitPreCommitHook != null) {
            targetHook.set(targetGitPreCommitHook)
        }
        onlyIf { task ->
            val hookFile = (task as InstallGitHookTask).targetHook.orNull?.asFile
            hookFile != null && InstallGitHookTask.canInstallTo(hookFile)
        }
    }

if (!providers.gradleProperty("isGithubActions").isPresent) {
    tasks.named("check") {
        dependsOn(installKtlintGitPreCommitHook)
    }
    tasks.matching { it.name == "prepareKotlinBuildScriptModel" }.configureEach {
        dependsOn(installKtlintGitPreCommitHook)
    }
}

tasks.withType<DependencyUpdatesTask> {
    rejectVersionIf {
        isNonStable(candidate.version) && !isNonStable(currentVersion)
    }

    filterConfigurations =
        Spec<Configuration> {
            !it.name.contains("ktlint", ignoreCase = true)
        }
}

fun isNonStable(version: String): Boolean {
    val stableKeyword = listOf("RELEASE", "FINAL", "GA").any { version.uppercase().contains(it) }
    val regex = "^[0-9,.v-]+(-r)?$".toRegex()
    val isStable = stableKeyword || regex.matches(version)
    return isStable.not()
}

val stagingMavenDir = layout.buildDirectory.dir("staging-maven")
val isMavenCentralTaskRequested =
    gradle.startParameter.taskNames.any { taskName ->
        val leafName = taskName.substringAfterLast(':')
        (leafName.contains("MavenCentral", ignoreCase = true) && !leafName.equals("dropMavenCentralDeployment", ignoreCase = true)) ||
            leafName.equals("publish", ignoreCase = true)
    }

tasks.register<Delete>("cleanStagingMaven") {
    group = "publishing"
    description = "Cleans root and subproject staging-maven directories."
    delete(stagingMavenDir)
    delete(subprojects.map { it.layout.buildDirectory.dir("staging-maven") })
}

dokka {
    moduleName.set("kotlinx-cbor")
    dokkaGeneratorIsolation.set(
        ProcessIsolation {
            maxHeapSize.set("2g")
            jvmArgs.add("-XX:MaxMetaspaceSize=1g")
        },
    )
    pluginsConfiguration.withType<DokkaHtmlPluginParameters>().configureEach {
        homepageLink.set("https://github.com/AndrewWestberg/kotlinx-cbor")
        footerMessage.set("Apache License, Version 2.0")
    }
    dokkaPublications.configureEach {
        failOnWarning.set(true)
        suppressObviousFunctions.set(true)
        suppressInheritedMembers.set(false)
    }
    dokkaPublications.named("html") {
        outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
        includes.from(layout.projectDirectory.file("docs/dokka-root.md"))
    }
}

dependencies {
    dokka(project(":kotlinx-cbor"))
    dokka(project(":kotlinx-cbor-dsl"))
    dokka(project(":kotlinx-cbor-cardano"))
    dokka(project(":kotlinx-cbor-cardano-dsl"))
}

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "jvm-test-suite")
    apply(plugin = Dependencies.KtlintPlugin.ID)
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = Dependencies.DokkaPlugin.ID)
    apply(plugin = Dependencies.DokkaPlugin.JAVADOC_ID)
    apply(plugin = "signing")
    apply(plugin = Dependencies.MavenPublishPlugin.ID)

    val subprojectName = project.name
    val mainKotlinSourceDir = layout.projectDirectory.dir("src/main/kotlin")
    val moduleDocFile = layout.projectDirectory.file("Module.md")

    configure<DokkaExtension> {
        dokkaGeneratorIsolation.set(
            ProcessIsolation {
                maxHeapSize.set("2g")
                jvmArgs.add("-XX:MaxMetaspaceSize=1g")
            },
        )
        pluginsConfiguration.withType<DokkaHtmlPluginParameters>().configureEach {
            homepageLink.set("https://github.com/AndrewWestberg/kotlinx-cbor")
            footerMessage.set("Apache License, Version 2.0")
        }
        dokkaPublications.configureEach {
            failOnWarning.set(true)
            suppressObviousFunctions.set(true)
            suppressInheritedMembers.set(false)
        }
        dokkaSourceSets.named("main") {
            documentedVisibilities.set(setOf(VisibilityModifier.Public, VisibilityModifier.Protected))
            jdkVersion.set(Versions.JAVA)
            skipEmptyPackages.set(true)
            reportUndocumented.set(true)
            includes.from(moduleDocFile)
            sourceLink {
                localDirectory.set(mainKotlinSourceDir)
                remoteUrl("https://github.com/AndrewWestberg/kotlinx-cbor/tree/master/$subprojectName/src/main/kotlin")
                remoteLineSuffix.set("#L")
            }
            externalDocumentationLinks.register("kotlinxCoroutines") {
                url("https://kotlinlang.org/api/kotlinx.coroutines/")
            }
        }
        dokkaSourceSets.matching { it.name != "main" }.configureEach {
            suppress.set(true)
        }
    }

    configure<KtlintExtension> {
        version.set(Versions.KTLINT)
    }

    if (stagedRootDir != null) {
        val currentProjectDir = projectDir.absoluteFile.normalize()
        val stagedSubprojectDir = stagedRootDir.resolve(currentProjectDir.relativeTo(repoRootDir).invariantSeparatorsPath)
        tasks.named<KtLintCheckTask>("runKtlintCheckOverKotlinScripts") {
            setSource(
                fileTree(stagedSubprojectDir) {
                    include("*.kts")
                },
            )
        }
        configure<KotlinJvmProjectExtension> {
            sourceSets.all {
                val kotlinSourceSet = this
                val checkTaskName = "runKtlintCheckOver${kotlinSourceSet.name.replaceFirstChar(Char::uppercaseChar)}SourceSet"
                tasks.named<KtLintCheckTask>(checkTaskName) {
                    val rebasedDirs =
                        kotlinSourceSet.kotlin.srcDirs.map { srcDir ->
                            val normalizedSrcDir = srcDir.absoluteFile.normalize()
                            val rel = normalizedSrcDir.relativeToOrNull(currentProjectDir)?.invariantSeparatorsPath
                            if (rel != null) stagedSubprojectDir.resolve(rel) else normalizedSrcDir
                        }
                    setSource(rebasedDirs)
                }
            }
        }
    }

    if (!providers.gradleProperty("isGithubActions").isPresent) {
        tasks.named("compileKotlin") {
            dependsOn(installKtlintGitPreCommitHook)
        }
        tasks.named("check") {
            dependsOn(installKtlintGitPreCommitHook)
        }
        tasks.matching { it.name == "prepareKotlinBuildScriptModel" }.configureEach {
            dependsOn(installKtlintGitPreCommitHook)
        }
    }

    dependencies {
        add("testImplementation", TestDependencies.Kotlintest.CORE)
        add("testImplementation", TestDependencies.Junit.JUPITER)
        add("testImplementation", TestDependencies.Google.TRUTH)
        add("testRuntimeOnly", TestDependencies.Junit.LAUNCHER)
    }

    // Kotlin's publishing helpers use this classpath; it does not affect the library.
    configurations.named("kotlinBouncyCastleConfiguration") {
        resolutionStrategy.force(Dependencies.Signing.PGP, Dependencies.Signing.PKIX)
    }

    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            allWarningsAsErrors.set(true)
            freeCompilerArgs.set(
                listOf(
                    "-Xjsr305=strict",
                    "-opt-in=kotlin.RequiresOptIn",
                    "-opt-in=kotlin.ExperimentalStdlibApi",
                ),
            )
            jvmTarget.set(JvmTarget.fromTarget(Versions.JAVA.toString()))
        }
    }

    val testTimeoutMinutes = providers.gradleProperty("testTimeoutMinutes").map(String::toLong)
    val junitDefaultTimeout = providers.systemProperty("junit.jupiter.execution.timeout.default")
    val junitLifecycleTimeout = providers.systemProperty("junit.jupiter.execution.timeout.lifecycle.method.default")
    val junitTimeoutMode = providers.systemProperty("junit.jupiter.execution.timeout.mode")
    val subprocessTimeoutSeconds = providers.systemProperty("kotlinx.cbor.subprocessTimeoutSeconds")

    tasks.withType<Test>().configureEach {
        maxHeapSize = "8g"
        timeout.set(testTimeoutMinutes.map(Duration::ofMinutes).orElse(Duration.ofMinutes(15)))
        systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
        systemProperty("junit.jupiter.execution.timeout.default", junitDefaultTimeout.getOrElse("1m"))
        systemProperty("junit.jupiter.execution.timeout.lifecycle.method.default", junitLifecycleTimeout.getOrElse("1m"))
        junitTimeoutMode.orNull?.let { mode ->
            systemProperty("junit.jupiter.execution.timeout.mode", mode)
        }
        subprocessTimeoutSeconds.orNull?.let { seconds ->
            systemProperty("kotlinx.cbor.subprocessTimeoutSeconds", seconds)
        }
        testLogging {
            events(TestLogEvent.FAILED)
            exceptionFormat = TestExceptionFormat.FULL
            showExceptions = true
            showCauses = true
            showStackTraces = true
        }
    }

    configure<JavaPluginExtension> {
        withJavadocJar()
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(Versions.JAVA))
        }
    }

    val dokkaJavadoc = tasks.named<DokkaGeneratePublicationTask>("dokkaGeneratePublicationJavadoc")
    tasks.named("javadoc") {
        enabled = false
    }
    tasks.named<Jar>("javadocJar") {
        from(dokkaJavadoc.flatMap { it.outputDirectory })
    }
    tasks.named("check") {
        dependsOn(dokkaJavadoc)
    }

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(Versions.JAVA)
        explicitApi()
        @OptIn(ExperimentalAbiValidation::class)
        abiValidation {
            binariesSource.set(BinariesSource.MAVEN_PUBLICATIONS)
        }
    }

    val javaExtension = extensions.getByType<JavaPluginExtension>()
    val samplesSourceSet = javaExtension.sourceSets.create("samples")
    val kotlinExtension = extensions.getByType<KotlinJvmProjectExtension>()
    val samplesCompilation = kotlinExtension.target.compilations.getByName("samples")
    check(samplesCompilation.allAssociatedCompilations.isEmpty()) {
        "samples compilation in ${project.path} must not associateWith main"
    }

    dependencies {
        add(samplesSourceSet.implementationConfigurationName, project)
    }

    tasks.named<KotlinCompile>("compileSamplesKotlin") {
        explicitApiMode.set(ExplicitApiMode.Disabled)
    }

    tasks.named<JavaCompile>("compileSamplesJava") {
        options.release.set(Versions.JAVA)
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }

    val javaToolchains = extensions.getByType<JavaToolchainService>()
    val configuredSubprocessTimeoutSeconds = subprocessTimeoutSeconds.map(String::toLong)
    val runSamples =
        tasks.register<RunSamplesTask>("runSamples") {
            group = "verification"
            description = "Compiles and executes all Kotlin and Java 21 sample programs in ${project.path}."
            samplesClassesDirs.from(samplesSourceSet.output.classesDirs)
            runtimeClasspath.from(samplesSourceSet.runtimeClasspath)
            sampleSources.from(samplesSourceSet.allSource)
            javaLauncher.set(
                javaToolchains.launcherFor {
                    languageVersion.set(JavaLanguageVersion.of(Versions.JAVA))
                },
            )
            modulePath.set(project.path)
            this.subprocessTimeoutSeconds.set(configuredSubprocessTimeoutSeconds)
            reportFile.set(layout.buildDirectory.file("reports/samples/runSamples.txt"))
        }

    tasks.named("test") {
        dependsOn(runSamples)
        dependsOn(verifyReadmeSamples)
    }

    tasks.named("check") {
        dependsOn(runSamples)
        dependsOn(verifyReadmeSamples)
    }

    configure<SigningExtension> {
        if (!providers.gradleProperty("signingInMemoryKey").isPresent) {
            useGpgCmd()
        }
    }

    configure<MavenPublishBaseExtension> {
        configure(
            KotlinJvm(
                javadocJar = JavadocJar.None(),
                sourcesJar = SourcesJar.Sources(),
            ),
        )
        publishToMavenCentral()
        val hasExplicitSigningProperty =
            providers.gradleProperty("signAllPublications").isPresent ||
                providers.gradleProperty("RELEASE_SIGNING_ENABLED").isPresent
        if (!hasExplicitSigningProperty && isMavenCentralTaskRequested) {
            signAllPublications()
        }
        pom {
            url.set("https://github.com/AndrewWestberg/kotlinx-cbor")
            licenses {
                license {
                    name.set("Apache 2.0")
                    url.set("https://github.com/AndrewWestberg/kotlinx-cbor/blob/master/LICENSE")
                }
            }
            developers {
                developer {
                    id.set("AndrewWestberg")
                    name.set("Andrew Westberg")
                    email.set("andrewwestberg@gmail.com")
                }
            }
            scm {
                connection.set("scm:git:git://github.com/AndrewWestberg/kotlinx-cbor.git")
                developerConnection.set("scm:git:ssh://github.com/AndrewWestberg/kotlinx-cbor.git")
                url.set("https://github.com/AndrewWestberg/kotlinx-cbor")
            }
        }
    }

    val subprojectStagingMavenDir = layout.buildDirectory.dir("staging-maven")

    configure<PublishingExtension> {
        repositories {
            maven {
                name = "stagingMaven"
                url = uri(subprojectStagingMavenDir)
            }
        }
    }

    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith("ToStagingMavenRepository")) {
            outputs.dir(subprojectStagingMavenDir)
            doFirst(CleanDirectoryAction(subprojectStagingMavenDir))
        }
    }

    @Suppress("UnstableApiUsage")
    configure<TestingExtension> {
        suites {
            val packagingTest =
                register<JvmTestSuite>("packagingTest") {
                    useJUnitJupiter(Versions.JUNIT)
                    dependencies {
                        implementation(project())
                        implementation(TestDependencies.Kotlintest.CORE)
                        runtimeOnly(TestDependencies.Junit.LAUNCHER)
                    }
                    targets.all {
                        testTask.configure {
                            val moduleGroup = project.group.toString()
                            val moduleVersion = project.version.toString()
                            val runtimeClasspathConfig = project.configurations.named("runtimeClasspath")
                            val runtimeArtifactsProvider =
                                runtimeClasspathConfig.flatMap { it.incoming.artifacts.resolvedArtifacts }

                            jvmArgumentProviders.add(
                                project.objects.newInstance<PublishingTestArgumentProvider>().apply {
                                    pomFile.set(
                                        project.tasks
                                            .named<GenerateMavenPom>("generatePomFileForMavenPublication")
                                            .flatMap { it.destinationFile },
                                    )
                                    mainJar.set(project.tasks.named<Jar>("jar").flatMap { it.archiveFile })
                                    runtimeClasspath.from(runtimeClasspathConfig)
                                    projectGroup.set(moduleGroup)
                                    projectVersion.set(Versions.PROJECT)
                                    coroutinesVersion.set(Versions.COROUTINES)
                                    kotlinVersion.set(Versions.KOTLIN_PLUGIN)
                                    runtimeCoordinates.set(
                                        runtimeArtifactsProvider.map(
                                            PublishingTestArgumentProvider.moduleCoordinatesTransformer(
                                                projectGroup = moduleGroup,
                                                projectVersion = moduleVersion,
                                            ),
                                        ),
                                    )
                                    runtimeArtifacts.set(runtimeArtifactsProvider)
                                    kotlinCompilerClasspath.from(
                                        project.configurations.named("kotlinCompilerClasspath"),
                                    )
                                },
                            )
                        }
                    }
                }

            tasks.named("check") {
                dependsOn(packagingTest)
            }
        }
    }
}

val rootGroupId = group.toString()
val subprojectStagingDirs =
    subprojects.map { subproject ->
        subproject.layout.buildDirectory.dir("staging-maven")
    }
val subprojectStagingTasks =
    subprojects.map { subproject ->
        "${subproject.path}:publishAllPublicationsToStagingMavenRepository"
    }
val subprojectDirectStagingTasks =
    subprojects.map { subproject ->
        subproject.tasks.withType<PublishToMavenRepository>().matching {
            it.name.endsWith("ToStagingMavenRepository")
        }
    }

val generateStagedPublicationManifest =
    tasks.register<GenerateStagedManifestTask>("generateStagedPublicationManifest") {
        group = "verification"
        description = "Verifies staged checksum sidecars and generates a timestamp-normalized publication manifest."
        dependsOn(subprojectStagingTasks)
        mustRunAfter(subprojectDirectStagingTasks)
        stagingRepoDirs.from(subprojectStagingDirs)
        groupId.set(rootGroupId)
        projectVersion.set(Versions.PROJECT)
        manifestFile.set(layout.buildDirectory.file("reports/verify-published-artifacts/staged-manifest.txt"))
    }

val dokkaHtmlPublication = tasks.named<DokkaGeneratePublicationTask>("dokkaGeneratePublicationHtml")

val verifyPublishedArtifacts =
    tasks.register<VerifyPublishedArtifactsTask>("verifyPublishedArtifacts") {
        group = "verification"
        description =
            "Publishes modules to isolated staging-maven directories and verifies digests, metadata, dependencies, JARs, and Dokka HTML."
        dependsOn(subprojectStagingTasks)
        dependsOn(
            subprojects.map { subproject ->
                "${subproject.path}:packagingTest"
            },
        )
        dependsOn(generateStagedPublicationManifest)
        dependsOn(dokkaHtmlPublication)
        mustRunAfter(subprojectDirectStagingTasks)
        stagedManifestFile.set(generateStagedPublicationManifest.flatMap { it.manifestFile })
        stagingRepoDirs.from(subprojectStagingDirs)
        dokkaHtmlDir.set(dokkaHtmlPublication.flatMap { it.outputDirectory })
        coreAbiFile.set(layout.projectDirectory.file("kotlinx-cbor/api/kotlinx-cbor.api"))
        dslAbiFile.set(layout.projectDirectory.file("kotlinx-cbor-dsl/api/kotlinx-cbor-dsl.api"))
        cardanoAbiFile.set(layout.projectDirectory.file("kotlinx-cbor-cardano/api/kotlinx-cbor-cardano.api"))
        cardanoDslAbiFile.set(layout.projectDirectory.file("kotlinx-cbor-cardano-dsl/api/kotlinx-cbor-cardano-dsl.api"))
        groupId.set(rootGroupId)
        projectVersion.set(Versions.PROJECT)
        coroutinesVersion.set(Versions.COROUTINES)
        kotlinVersion.set(Versions.KOTLIN_PLUGIN)
        reportFile.set(layout.buildDirectory.file("reports/verify-published-artifacts/summary.txt"))
    }

tasks.named("check") {
    dependsOn(verifyPublishedArtifacts)
}
