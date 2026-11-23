import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    id(Dependencies.VersionsPlugin.ID) version Versions.GRADLE_VERSIONS_PLUGIN
    id(Dependencies.KtlintPlugin.ID) version Versions.KTLINT_PLUGIN
    kotlin(Dependencies.KotlinPlugin.JVM_ID) version Versions.KOTLIN_PLUGIN
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID) version Versions.MAVEN_PUBLISH_PLUGIN
}

group = "kotlinx.cbor"
version = Versions.PROJECT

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

repositories {
    mavenCentral()
    maven {
        name = "jitpack.io"
        url = uri("https://jitpack.io")
    }
}

dependencies {
    api(Dependencies.Coroutines.CORE)

    testImplementation(TestDependencies.Kotlintest.CORE)
    testImplementation(TestDependencies.Junit.JUPITER)
    testImplementation(TestDependencies.Kotest.JUNIT5)
    testImplementation(TestDependencies.Kotest.PROPERTY)
    testImplementation(TestDependencies.Google.TRUTH)
    testRuntimeOnly(TestDependencies.Junit.LAUNCHER)
}

// Kotlin's publishing helpers use this classpath; it does not affect the library.
configurations.named("kotlinBouncyCastleConfiguration") {
    resolutionStrategy.force(Dependencies.Signing.PGP, Dependencies.Signing.PKIX)
}

// The comparison library is opt-in and never enters the published/runtime main classpath.
val benchmark by sourceSets.creating
kotlin.target.compilations
    .getByName("benchmark")
    .associateWith(kotlin.target.compilations.getByName("main"))
configurations[benchmark.implementationConfigurationName].extendsFrom(configurations["implementation"])
configurations[benchmark.runtimeOnlyConfigurationName].extendsFrom(configurations["runtimeOnly"])
dependencies {
    add(benchmark.implementationConfigurationName, sourceSets["main"].output)
    providers.gradleProperty("cbortreeJar").orNull?.let {
        add(benchmark.implementationConfigurationName, files(it))
    }
    add(benchmark.implementationConfigurationName, Dependencies.Benchmark.FASTUTIL)
    add(benchmark.implementationConfigurationName, Dependencies.Benchmark.JSON)
}

tasks.named("compileBenchmarkKotlin") {
    doFirst {
        val jar = providers.gradleProperty("cbortreeJar").orNull
        require(jar != null && file(jar).isFile) {
            "Benchmark requires -PcbortreeJar=/path/to/cbortree.jar (comparison-only dependency)"
        }
    }
}

val benchmarkArgs =
    providers
        .gradleProperty("benchmarkArgs")
        .getOrElse("")
        .split(' ')
        .filter(String::isNotBlank)
val benchmarkMode = benchmarkArgs.lastOrNull { it.startsWith("--mode=") }?.substringAfter('=')
val fetchBenchmarkFixture by tasks.registering(Exec::class) {
    onlyIf { benchmarkMode in listOf("guild", "preprod", "mainnet") && benchmarkArgs.none { it.startsWith("--file=") } }
    commandLine("bash", "scripts/fetch-fixtures.sh", benchmarkMode.orEmpty())
}

tasks.register<JavaExec>("cborBenchmark") {
    group = "benchmark"
    description = "Compare CborChannel and an optional local cbortree jar on identical CBOR inputs"
    dependsOn(fetchBenchmarkFixture)
    classpath = benchmark.runtimeClasspath
    mainClass.set("kotlinx.cbor.benchmark.CborBenchmarkKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(Versions.JAVA)) })
    jvmArgs("-Xms2g", "-Xmx2g")
    providers.gradleProperty("benchmarkJvmArgs").orNull?.let { jvmArgs(it.split(' ').filter(String::isNotBlank)) }
    args(benchmarkArgs)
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

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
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

tasks.processTestResources {
    exclude("guild.cbor", "preprod.cbor", "mainnet.cbor")
}

val pomFile = layout.buildDirectory.file("publications/maven/pom-default.xml")
val mainJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val runtimeArtifacts = configurations.named("runtimeClasspath").flatMap { it.incoming.artifacts.resolvedArtifacts }
val kotlinCompilerFiles = configurations.named("kotlinCompilerClasspath")
val ledgerDir =
    providers
        .gradleProperty("ledgerDir")
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)

tasks.test {
    dependsOn("generatePomFileForMavenPublication", mainJar, "sourcesJar", "plainJavadocJar")
    useJUnitPlatform {
        if (ledgerDir == null) {
            excludeTags("ledger")
        }
    }
    ledgerDir?.let {
        val dir = file(it)
        inputs.files(fileTree(dir) { include("*.cbor") })
        systemProperty("kotlinx.cbor.ledgerDir", dir.absolutePath)
    }
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val sourcesJarFile =
                tasks
                    .named<AbstractArchiveTask>("sourcesJar")
                    .get()
                    .archiveFile
                    .get()
                    .asFile
            val javadocJarFile =
                tasks
                    .named<AbstractArchiveTask>("plainJavadocJar")
                    .get()
                    .archiveFile
                    .get()
                    .asFile
            val artifactEntries =
                runtimeArtifacts.get().mapNotNull { artifact ->
                    val id = artifact.id.componentIdentifier as? org.gradle.api.artifacts.component.ModuleComponentIdentifier
                    id?.let { "${it.group}:${it.module}:${it.version}=${artifact.file.absolutePath}" }
                }
            listOf(
                "-Dkotlinx.cbor.pomFile=${pomFile.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.mainJar=${mainJar.get().asFile.absolutePath}",
                "-Dkotlinx.cbor.sourcesJar=${sourcesJarFile.absolutePath}",
                "-Dkotlinx.cbor.javadocJar=${javadocJarFile.absolutePath}",
                "-Dkotlinx.cbor.resolvedArtifacts=${artifactEntries.joinToString("|")}",
                "-Dkotlinx.cbor.kotlinCompilerClasspath=${kotlinCompilerFiles.get().files.joinToString(
                    File.pathSeparator
                ) { it.absolutePath }}",
            )
        }
    )
}

tasks.withType<Test> {
    maxHeapSize = "8g"
}

val mainnetFixture = providers.gradleProperty("mainnetFixture").isPresent
val fetchLedgerFixtures by tasks.registering(Exec::class) {
    onlyIf { ledgerDir == null }
    commandLine("bash", "scripts/fetch-fixtures.sh", "guild", "preprod")
    if (mainnetFixture) args("mainnet")
}
tasks.register<Test>("ledgerTest") {
    group = "verification"
    description = "Verify the GitHub ledger fixtures; use -PmainnetFixture to include the large mainnet snapshot"
    dependsOn(fetchLedgerFixtures)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("ledger")
        includeEngines("junit-jupiter")
        if (!mainnetFixture) excludeTags("mainnet")
    }
    val configuredLedgerDir = ledgerDir?.let(::file)
    if (configuredLedgerDir != null) {
        inputs.files(fileTree(configuredLedgerDir) { include("*.cbor") })
        systemProperty("kotlinx.cbor.ledgerDir", configuredLedgerDir.absolutePath)
    } else {
        val fixturesDir = layout.buildDirectory.dir("fixtures")
        inputs.dir(fixturesDir)
        jvmArgumentProviders.add(
            CommandLineArgumentProvider {
                listOf("-Dkotlinx.cbor.ledgerDir=${fixturesDir.get().asFile.absolutePath}")
            }
        )
    }
    if (mainnetFixture) {
        minHeapSize = "8g"
        maxHeapSize = "64g"
        jvmArgs("-XX:MaxDirectMemorySize=8g")
    }
}

kotlin {
    jvmToolchain(Versions.JAVA)
}

signing {
    useGpgCmd()
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.gradleProperty("RELEASE_SIGNING_ENABLED").map(String::toBoolean).getOrElse(true)) {
        signAllPublications()
    }
    coordinates("kotlinx.cbor", "kotlinx-cbor", version.toString())
    pom {
        name.set("KotlinX Cbor")
        description.set("Kotlin Cbor implementation")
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
