plugins {
    `java-library`
    kotlin(Dependencies.KotlinPlugin.JVM_ID)
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID)
}

dependencies {
    api(project(":kotlinx-cbor"))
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
        inputs.files(fileTree(dir) { include("*.cbor") })
        systemProperty("kotlinx.cbor.ledgerDir", dir.absolutePath)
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

val fetchLedgerFixtures =
    tasks.register<Exec>("fetchLedgerFixtures") {
        workingDir = rootProject.projectDir
        onlyIf { ledgerDir == null }
        inputs.file(fetchFixturesScript).withPathSensitivity(PathSensitivity.NONE)
        inputs.file(fixturesChecksums).withPathSensitivity(PathSensitivity.NONE)
        inputs.property("fixtureNames", ledgerFixtureNames)
        outputs.files(expectedLedgerFixtures)
        outputs.cacheIf { false }
        commandLine("bash", "scripts/fetch-fixtures.sh")
        args(ledgerFixtureNames)
    }

tasks.register<Test>("ledgerTest") {
    group = "verification"
    description = "Verify the GitHub ledger fixtures; use -PmainnetFixture to include the large mainnet snapshot"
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
        inputs.files(fileTree(configuredLedgerDir) { include("*.cbor") })
        systemProperty("kotlinx.cbor.ledgerDir", configuredLedgerDir.absolutePath)
    } else {
        inputs.file(fixturesChecksums).withPathSensitivity(PathSensitivity.NONE)
        outputs.upToDateWhen {
            expectedLedgerFixtures.all { it.get().asFile.isFile }
        }
        jvmArgumentProviders.add(
            CommandLineArgumentProvider {
                listOf("-Dkotlinx.cbor.ledgerDir=${fixturesDir.get().asFile.absolutePath}")
            },
        )
        doFirst {
            val missingFixtures =
                expectedLedgerFixtures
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
    coordinates("kotlinx.cbor", "kotlinx-cbor-cardano", version.toString())
    pom {
        name.set("KotlinX Cbor Cardano")
        description.set("Cardano CDDL, ledger, Plutus Data, and Ouroboros CBOR extensions for KotlinX Cbor")
    }
}
