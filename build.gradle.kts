import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.plugins.signing.SigningExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask

plugins {
    id("base")
    id(Dependencies.VersionsPlugin.ID) version Versions.GRADLE_VERSIONS_PLUGIN
    id(Dependencies.KtlintPlugin.ID) version Versions.KTLINT_PLUGIN
    kotlin(Dependencies.KotlinPlugin.JVM_ID) version Versions.KOTLIN_PLUGIN apply false
    id(Dependencies.MavenPublishPlugin.ID) version Versions.MAVEN_PUBLISH_PLUGIN apply false
}

allprojects {
    group = "kotlinx.cbor"
    version = Versions.PROJECT

    repositories {
        mavenCentral()
        maven {
            name = "jitpack.io"
            url = uri("https://jitpack.io")
        }
    }

    val internalKtlintGitFilter = providers.gradleProperty("internalKtlintGitFilter")
    tasks.withType<BaseKtLintCheckTask>().configureEach {
        inputs.property("internalKtlintGitFilter", internalKtlintGitFilter).optional(true)
        outputs.upToDateWhen { !internalKtlintGitFilter.isPresent }
        doFirst {
            if (internalKtlintGitFilter.isPresent) {
                outputs.files.files
                    .filter { it.name.endsWith("_errors.bin") }
                    .forEach(File::delete)
            }
        }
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
    kotlinScriptAdditionalPaths {
        include(
            fileTree("buildSrc") {
                include("**/*.kt", "**/*.kts")
                exclude("build/**", ".gradle/**", ".kotlin/**")
            },
        )
    }
}

if (!project.hasProperty("isGithubActions") && rootProject.file(".git").exists()) {
    val addKtlintPreCommitHook = tasks.named("addKtlintCheckGitPreCommitHook")
    tasks.named("check") {
        dependsOn(addKtlintPreCommitHook)
    }
    tasks.matching { it.name == "prepareKotlinBuildScriptModel" }.configureEach {
        dependsOn(addKtlintPreCommitHook)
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

subprojects {
    apply(plugin = "java-library")
    apply(plugin = Dependencies.KtlintPlugin.ID)
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "signing")
    apply(plugin = Dependencies.MavenPublishPlugin.ID)

    configure<KtlintExtension> {
        version.set(Versions.KTLINT)
    }

    if (!project.hasProperty("isGithubActions") && rootProject.file(".git").exists()) {
        val addKtlintPreCommitHook = rootProject.tasks.named("addKtlintCheckGitPreCommitHook")
        tasks.named("compileKotlin") {
            dependsOn(addKtlintPreCommitHook)
        }
        tasks.named("check") {
            dependsOn(addKtlintPreCommitHook)
        }
        tasks.matching { it.name == "prepareKotlinBuildScriptModel" }.configureEach {
            dependsOn(addKtlintPreCommitHook)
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

    tasks.withType<Test>().configureEach {
        maxHeapSize = "8g"
    }

    configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(Versions.JAVA))
        }
    }

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(Versions.JAVA)
    }

    configure<SigningExtension> {
        useGpgCmd()
    }

    configure<MavenPublishBaseExtension> {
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
}

evaluationDependsOnChildren()

val coreProject = project(":kotlinx-cbor")
val cardanoProject = project(":kotlinx-cbor-cardano")

val corePomFile = coreProject.layout.buildDirectory.file("publications/maven/pom-default.xml")
val coreMainJar = coreProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
val coreSourcesJar = coreProject.tasks.named<AbstractArchiveTask>("sourcesJar").flatMap { it.archiveFile }
val coreJavadocJar = coreProject.tasks.named<AbstractArchiveTask>("plainJavadocJar").flatMap { it.archiveFile }
val coreRuntimeArtifacts = coreProject.configurations.named("runtimeClasspath").flatMap { it.incoming.artifacts.resolvedArtifacts }
val coreKotlinCompilerFiles = coreProject.configurations.named("kotlinCompilerClasspath")

val cardanoPomFile = cardanoProject.layout.buildDirectory.file("publications/maven/pom-default.xml")
val cardanoMainJar = cardanoProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
val cardanoSourcesJar = cardanoProject.tasks.named<AbstractArchiveTask>("sourcesJar").flatMap { it.archiveFile }
val cardanoJavadocJar = cardanoProject.tasks.named<AbstractArchiveTask>("plainJavadocJar").flatMap { it.archiveFile }
val cardanoRuntimeArtifacts =
    cardanoProject.configurations.named("runtimeClasspath").flatMap { it.incoming.artifacts.resolvedArtifacts }

coreProject.tasks.named<Test>("test") {
    dependsOn(
        coreProject.tasks.named("generatePomFileForMavenPublication"),
        coreMainJar,
        coreSourcesJar,
        coreJavadocJar,
        cardanoProject.tasks.named("generatePomFileForMavenPublication"),
        cardanoMainJar,
        cardanoSourcesJar,
        cardanoJavadocJar,
    )
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val coreArtifactEntries =
                coreRuntimeArtifacts.get().mapNotNull { artifact ->
                    val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                    id?.let { "${it.group}:${it.module}:${it.version}=${artifact.file.absolutePath}" }
                }
            val cardanoModuleEntries =
                cardanoRuntimeArtifacts.get().mapNotNull { artifact ->
                    val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                    id?.let { "${it.group}:${it.module}:${it.version}=${artifact.file.absolutePath}" }
                }
            val cardanoArtifactEntries =
                listOf("kotlinx.cbor:kotlinx-cbor:${Versions.PROJECT}=${coreMainJar.get().asFile.absolutePath}") +
                    cardanoModuleEntries
            listOf(
                "-Dkotlinx.cbor.pomFile=${corePomFile.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.mainJar=${coreMainJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.sourcesJar=${coreSourcesJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.javadocJar=${coreJavadocJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.resolvedArtifacts=${coreArtifactEntries.joinToString("|")}",
                "-Dkotlinx.cbor.cardano.pomFile=${cardanoPomFile.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.cardano.mainJar=${cardanoMainJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.cardano.sourcesJar=${cardanoSourcesJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.cardano.javadocJar=${cardanoJavadocJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.cardano.resolvedArtifacts=${cardanoArtifactEntries.distinct().joinToString("|")}",
                "-Dkotlinx.cbor.kotlinCompilerClasspath=${coreKotlinCompilerFiles.get().files.joinToString(
                    File.pathSeparator,
                ) { it.absolutePath }}",
            )
        },
    )
}
