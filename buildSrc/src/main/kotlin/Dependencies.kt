object Dependencies {
    object VersionsPlugin {
        const val VERSION = "0.51.0"
        const val ID = "com.github.ben-manes.versions"
    }

    object KtlintPlugin {
        const val VERSION = "12.1.0"
        const val ID = "org.jlleitschuh.gradle.ktlint"
    }

    object KotlinLogging {
        const val OSHAI_VERSION = "6.0.3"
        const val LOG4J_VERSION = "2.23.1"

        const val OSHAI = "io.github.oshai:kotlin-logging:$OSHAI_VERSION"
        const val LOG4J_CORE = "org.apache.logging.log4j:log4j-core:$LOG4J_VERSION"
        const val LOG4J_API = "org.apache.logging.log4j:log4j-api:$LOG4J_VERSION"
        const val LOG4J_SLF4J = "org.apache.logging.log4j:log4j-slf4j-impl:$LOG4J_VERSION"
    }

    object KotlinPlugin {
        const val VERSION = "1.9.23"
        const val JVM_ID = "jvm"
    }

    object Coroutines {
        private const val VERSION = "1.8.0"

        const val CORE = "org.jetbrains.kotlinx:kotlinx-coroutines-core:$VERSION"
        const val JDK8 = "org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:$VERSION"
        const val TEST = "org.jetbrains.kotlinx:kotlinx-coroutines-test:$VERSION"
    }

    object KtLint {
        const val VERSION = "1.2.1"
    }

    object Ktor {
        private const val VERSION = "2.3.8"

        const val IO = "io.ktor:ktor-io-jvm:$VERSION"
    }

    object KotlinX {
        object Io {
            const val VERSION = "0.3.2"

            const val CORE = "org.jetbrains.kotlinx:kotlinx-io-core:$VERSION"
        }
    }
}
