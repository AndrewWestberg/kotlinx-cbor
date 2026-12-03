plugins {
    `java-library`
    kotlin(Dependencies.KotlinPlugin.JVM_ID)
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID)
}

dependencies {
    api(project(":kotlinx-cbor-cardano"))
    api(project(":kotlinx-cbor-dsl"))
}

tasks.test {
    useJUnitPlatform()
}

mavenPublishing {
    coordinates("technology.westberg", "kotlinx-cbor-cardano-dsl", version.toString())
    pom {
        name.set("KotlinX Cbor Cardano DSL")
        description.set("Kotlin DSL for Cardano ledger models, native scripts, and PlutusData with kotlinx-cbor-cardano")
    }
}
