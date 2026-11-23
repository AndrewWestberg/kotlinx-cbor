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
val fetchLedgerFixtures =
    tasks.register<Exec>("fetchLedgerFixtures") {
        workingDir = rootProject.projectDir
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
    val configuredLedgerDir = ledgerDir?.let(rootProject::file)
    if (configuredLedgerDir != null) {
        inputs.files(fileTree(configuredLedgerDir) { include("*.cbor") })
        systemProperty("kotlinx.cbor.ledgerDir", configuredLedgerDir.absolutePath)
    } else {
        val fixturesDir = rootProject.layout.buildDirectory.dir("fixtures")
        inputs.dir(fixturesDir)
        jvmArgumentProviders.add(
            CommandLineArgumentProvider {
                listOf("-Dkotlinx.cbor.ledgerDir=${fixturesDir.get().asFile.absolutePath}")
            },
        )
    }
    if (mainnetFixture) {
        minHeapSize = "8g"
        maxHeapSize = "64g"
        jvmArgs("-XX:MaxDirectMemorySize=8g")
    }
}

mavenPublishing {
    coordinates("kotlinx.cbor", "kotlinx-cbor-cardano", version.toString())
    pom {
        name.set("KotlinX Cbor Cardano")
        description.set("Cardano CDDL, ledger, Plutus Data, and Ouroboros CBOR extensions for KotlinX Cbor")
    }
}
