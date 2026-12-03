plugins {
    `java-library`
    kotlin(Dependencies.KotlinPlugin.JVM_ID)
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID)
}

dependencies {
    api(project(":kotlinx-cbor"))
}

tasks.test {
    useJUnitPlatform()
}

mavenPublishing {
    coordinates("technology.westberg", "kotlinx-cbor-dsl", version.toString())
    pom {
        name.set("KotlinX Cbor DSL")
        description.set("Kotlin DSL for constructing and streaming RFC 8949 CBOR data with kotlinx-cbor")
    }
}
