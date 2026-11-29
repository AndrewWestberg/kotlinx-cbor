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
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.plugins.signing.SigningExtension
import org.gradle.testing.base.TestingExtension
import org.jetbrains.dokka.gradle.DokkaExtension
import org.jetbrains.dokka.gradle.tasks.DokkaGeneratePublicationTask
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
val stagedTargets: Set<String>? =
    ktlintStagedTargetsFileProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            val resolved = baseFile.absoluteFile.normalize()
            require(resolved.isFile) {
                "Missing ktlintStagedTargetsFile: ${resolved.absolutePath}"
            }
            providers
                .fileContents(layout.file(providers.provider { resolved }))
                .asBytes
                .get()
                .toString(Charsets.UTF_8)
                .split('\u0000')
                .map { it.replace('\\', '/').removePrefix("./").trimStart('/') }
                .filter(String::isNotEmpty)
                .toHashSet()
        }

allprojects {
    group = "kotlinx.cbor"
    version = Versions.PROJECT

    val internalKtlintGitFilter = providers.gradleProperty("internalKtlintGitFilter")
    val stagedDirProp = ktlintStagedDirProvider
    val stagedTargetsProp = ktlintStagedTargetsFileProvider
    val stagedDir = stagedRootDir
    val rootDirFile = repoRootDir
    val targetSet = stagedTargets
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
        if (targetSet != null) {
            val matchRoot = stagedDir ?: rootDirFile
            val targetPaths = targetSet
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
                    relPath != null &&
                        (relPath.endsWith(".kt") || relPath.endsWith(".kts")) &&
                        relPath in targetPaths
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

val checkLineEndings =
    tasks.register<CheckLineEndingsTask>("checkLineEndings") {
        val stagedDir = stagedRootDir
        val isStagedLineEndingsCheck = stagedDir != null
        val baseDirectory =
            if (stagedDir != null) {
                objects.directoryProperty().fileValue(stagedDir).get()
            } else {
                layout.projectDirectory
            }
        group = "verification"
        description = "Checks tracked text files for LF/CRLF line endings, trailing whitespace, and final newlines."
        rootDirectory.set(baseDirectory)
        reportFile.set(layout.buildDirectory.file("reports/line-endings/checkLineEndings.txt"))
        outputs.cacheIf { !isStagedLineEndingsCheck }
        outputs.upToDateWhen { !isStagedLineEndingsCheck }
        sourceFiles.from(
            baseDirectory.files(
                ".editorconfig",
                ".gitattributes",
                ".gitignore",
                ".idea/gradle.xml",
                ".idea/ktlint-plugin.xml",
                ".idea/misc.xml",
                ".idea/vcs.xml",
                "buildSrc/.gitignore",
            ),
            fileTree(baseDirectory) {
                include(
                    ".agent/**",
                    ".github/**",
                    "AGENTS.md",
                    "LICENSE",
                    "gradlew",
                    "*.kts",
                    "*.md",
                    "*.properties",
                    "buildSrc/*.kts",
                    "buildSrc/*.properties",
                    "buildSrc/src/**",
                    "gradle/wrapper/*.properties",
                    "kotlinx-cbor/*.kts",
                    "kotlinx-cbor/api/**",
                    "kotlinx-cbor/src/**",
                    "kotlinx-cbor-cardano/*.kts",
                    "kotlinx-cbor-cardano/api/**",
                    "kotlinx-cbor-cardano/src/**",
                    "scripts/**",
                )
                exclude(
                    "**/build/**",
                    "**/.gradle/**",
                    "**/.kotlin/**",
                    "**/*.bat",
                    "**/*.jar",
                    "**/*.cbor",
                    "**/*.zst",
                )
            },
        )
        crlfFiles.from(
            fileTree(baseDirectory) {
                include("*.bat", "scripts/**/*.bat")
                exclude("**/build/**", "**/.gradle/**", "**/.kotlin/**")
            },
        )
    }

tasks.named("ktlintCheck") {
    dependsOn(checkLineEndings)
}

tasks.named("check") {
    dependsOn(checkLineEndings)
}

tasks.named("addKtlintCheckGitPreCommitHook") {
    enabled = false
}

val targetGitPreCommitHook = InstallGitHookTask.resolveTargetHook(repoRootDir)
val installKtlintGitPreCommitHook =
    if (targetGitPreCommitHook != null) {
        tasks.register<InstallGitHookTask>("installKtlintGitPreCommitHook") {
            group = "verification"
            description = "Installs the tracked ktlint Git pre-commit hook."
            hookScript.set(layout.projectDirectory.file("scripts/git-pre-commit.sh"))
            targetHook.set(targetGitPreCommitHook)
        }
    } else {
        null
    }

if (!providers.gradleProperty("isGithubActions").isPresent && installKtlintGitPreCommitHook != null) {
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

val cleanStagingMaven =
    tasks.register<Delete>("cleanStagingMaven") {
        group = "publishing"
        description = "Cleans build/staging-maven before staging publications."
        delete(stagingMavenDir)
    }

dokka {
    dokkaGeneratorIsolation.set(
        ProcessIsolation {
            maxHeapSize.set("2g")
            jvmArgs.add("-XX:MaxMetaspaceSize=1g")
        },
    )
    dokkaPublications.configureEach {
        failOnWarning.set(true)
    }
    dokkaPublications.named("html") {
        outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
    }
}

dependencies {
    dokka(project(":kotlinx-cbor"))
    dokka(project(":kotlinx-cbor-cardano"))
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

    configure<DokkaExtension> {
        dokkaGeneratorIsolation.set(
            ProcessIsolation {
                maxHeapSize.set("2g")
                jvmArgs.add("-XX:MaxMetaspaceSize=1g")
            },
        )
        dokkaPublications.configureEach {
            failOnWarning.set(true)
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

    if (!providers.gradleProperty("isGithubActions").isPresent && installKtlintGitPreCommitHook != null) {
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
        add("testImplementation", TestDependencies.Kotest.JUNIT5)
        add("testImplementation", TestDependencies.Kotest.PROPERTY)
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
    val kotestTimeoutMillis = providers.systemProperty("kotest.framework.timeout")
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
        systemProperty("kotest.framework.timeout", kotestTimeoutMillis.getOrElse("60000"))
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
    tasks.named<Jar>("javadocJar") {
        from(dokkaJavadoc.flatMap { it.outputDirectory })
    }

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(Versions.JAVA)
        explicitApi()
        @OptIn(ExperimentalAbiValidation::class)
        abiValidation {
            binariesSource.set(BinariesSource.MAVEN_PUBLICATIONS)
        }
    }

    configure<SigningExtension> {
        useGpgCmd()
    }

    configure<MavenPublishBaseExtension> {
        configure(
            KotlinJvm(
                javadocJar = JavadocJar.None(),
                sourcesJar = SourcesJar.Sources(),
            ),
        )
        publishToMavenCentral()
        if (providers.gradleProperty("RELEASE_SIGNING_ENABLED").map(String::toBoolean).getOrElse(true)) {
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

    configure<PublishingExtension> {
        repositories {
            maven {
                name = "stagingMaven"
                url = uri(stagingMavenDir)
            }
        }
    }

    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith("ToStagingMavenRepository")) {
            dependsOn(cleanStagingMaven)
        }
    }

    @Suppress("UnstableApiUsage")
    configure<TestingExtension> {
        suites {
            val publishingTest =
                register<JvmTestSuite>("publishingTest") {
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
                                    sourcesJar.set(
                                        project.tasks
                                            .named<AbstractArchiveTask>("sourcesJar")
                                            .flatMap { it.archiveFile },
                                    )
                                    javadocJar.set(
                                        project.tasks
                                            .named<AbstractArchiveTask>("javadocJar")
                                            .flatMap { it.archiveFile },
                                    )
                                    runtimeClasspath.from(runtimeClasspathConfig)
                                    projectGroup.set(moduleGroup)
                                    projectVersion.set(moduleVersion)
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
                dependsOn(publishingTest)
            }
        }
    }
}

val dokkaHtmlPublication = tasks.named<DokkaGeneratePublicationTask>("dokkaGeneratePublicationHtml")

tasks.register<VerifyPublishedArtifactsTask>("verifyPublishedArtifacts") {
    group = "verification"
    description = "Publishes modules to build/staging-maven and verifies POMs, .module metadata, JARs, and Dokka HTML."
    dependsOn(
        subprojects.map { subproject ->
            "${subproject.path}:publishAllPublicationsToStagingMavenRepository"
        },
    )
    dependsOn(dokkaHtmlPublication)
    stagingRepoDir.set(stagingMavenDir)
    dokkaHtmlDir.set(dokkaHtmlPublication.flatMap { it.outputDirectory })
    groupId.set(project.group.toString())
    projectVersion.set(project.version.toString())
    reportFile.set(layout.buildDirectory.file("reports/verify-published-artifacts/summary.txt"))
}
