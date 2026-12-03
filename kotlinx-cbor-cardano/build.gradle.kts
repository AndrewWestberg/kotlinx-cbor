import java.time.Duration

plugins {
    `java-library`
    kotlin(Dependencies.KotlinPlugin.JVM_ID)
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID)
}

dependencies {
    api(project(":kotlinx-cbor"))
    testImplementation(project(":kotlinx-cbor-dsl"))
}

tasks.processTestResources {
    exclude("guild.cbor", "preprod.cbor", "mainnet.cbor")
}

val ledgerDir =
    providers
        .gradleProperty("ledgerDir")
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)

tasks.test {
    useJUnitPlatform {
        if (ledgerDir == null) {
            excludeTags("ledger")
        }
    }
    ledgerDir?.let {
        val dir = rootProject.file(it)
        jvmArgumentProviders.add(
            objects.newInstance<LedgerDirTestArgumentProvider>().apply {
                this.ledgerDir.set(dir)
                ledgerFiles.from(fileTree(dir) { include("*.cbor") })
            },
        )
    }
}

val mainnetFixture = providers.gradleProperty("mainnetFixture").isPresent
val ledgerFixtureNames =
    buildList {
        add("guild")
        add("preprod")
        if (mainnetFixture) add("mainnet")
    }
val fixturesDir = rootProject.layout.buildDirectory.dir("fixtures")
val expectedLedgerFixtures =
    ledgerFixtureNames.map { name ->
        fixturesDir.map { it.file("$name.cbor") }
    }
val fetchFixturesScript = rootProject.layout.projectDirectory.file("scripts/fetch-fixtures.sh")
val fixturesChecksums = rootProject.layout.projectDirectory.file("scripts/fixtures.sha256")

val fixtureTaskTimeoutMinutes = providers.gradleProperty("fixtureTaskTimeoutMinutes").map(String::toLong)
val fixtureDownloadTimeout = providers.environmentVariable("FIXTURE_DOWNLOAD_TIMEOUT")
val ledgerTestTimeoutMinutes = providers.gradleProperty("testTimeoutMinutes").map(String::toLong)

val fetchLedgerFixtures =
    tasks.register<Exec>("fetchLedgerFixtures") {
        val downloadFixtures = ledgerDir == null
        workingDir = rootProject.projectDir
        timeout.set(fixtureTaskTimeoutMinutes.map(Duration::ofMinutes).orElse(Duration.ofMinutes(10)))
        onlyIf { downloadFixtures }
        inputs.file(fetchFixturesScript).withPathSensitivity(PathSensitivity.NONE)
        inputs.file(fixturesChecksums).withPathSensitivity(PathSensitivity.NONE)
        inputs.property("fixtureNames", ledgerFixtureNames)
        outputs.files(expectedLedgerFixtures)
        outputs.cacheIf { false }
        fixtureDownloadTimeout.orNull?.let { downloadTimeout ->
            environment("FIXTURE_DOWNLOAD_TIMEOUT", downloadTimeout)
        }
        commandLine("bash", "scripts/fetch-fixtures.sh")
        args(ledgerFixtureNames)
    }

tasks.register<Test>("ledgerTest") {
    group = "verification"
    description = "Verify the GitHub ledger fixtures; use -PmainnetFixture to include the large mainnet snapshot"
    timeout.set(ledgerTestTimeoutMinutes.map(Duration::ofMinutes).orElse(Duration.ofMinutes(30)))
    dependsOn(fetchLedgerFixtures)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    inputs.property("mainnetFixture", mainnetFixture)
    useJUnitPlatform {
        includeTags("ledger")
        includeEngines("junit-jupiter")
        if (!mainnetFixture) excludeTags("mainnet")
    }
    val configuredLedgerDir = ledgerDir?.let(rootProject::file)
    if (configuredLedgerDir != null) {
        jvmArgumentProviders.add(
            objects.newInstance<LedgerDirTestArgumentProvider>().apply {
                this.ledgerDir.set(configuredLedgerDir)
                ledgerFiles.from(fileTree(configuredLedgerDir) { include("*.cbor") })
            },
        )
    } else {
        val expectedFixtures = expectedLedgerFixtures
        val checksumsFile = fixturesChecksums
        val defaultFixturesDir = fixturesDir
        outputs.upToDateWhen {
            expectedFixtures.all { it.get().asFile.isFile }
        }
        jvmArgumentProviders.add(
            objects.newInstance<LedgerDirTestArgumentProvider>().apply {
                this.ledgerDir.set(defaultFixturesDir)
                this.fixturesChecksums.set(checksumsFile)
            },
        )
        doFirst {
            val missingFixtures =
                expectedFixtures
                    .map { it.get().asFile }
                    .filterNot { it.isFile }
            if (missingFixtures.isNotEmpty()) {
                throw GradleException(
                    "Missing expected ledger fixture(s): ${missingFixtures.joinToString { it.absolutePath }}",
                )
            }
        }
    }
    if (mainnetFixture) {
        maxHeapSize = "512m"
    }
}

mavenPublishing {
    coordinates("technology.westberg", "kotlinx-cbor-cardano", version.toString())
    pom {
        name.set("KotlinX Cbor Cardano")
        description.set("Cardano CDDL, ledger, and Plutus Data CBOR extensions for KotlinX Cbor")
    }
}
