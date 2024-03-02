object Dependencies {
    object VersionsPlugin {
        const val VERSION = "0.51.0"
        const val ID = "com.github.ben-manes.versions"
    }

    object KtlintPlugin {
        const val VERSION = "12.1.0"
        const val ID = "org.jlleitschuh.gradle.ktlint"
    }

    object KotlinPlugin {
        const val VERSION = "1.9.22"
        const val JVM_ID = "jvm"
    }

    object Coroutines {
        private const val VERSION = "1.8.0"

        const val CORE = "org.jetbrains.kotlinx:kotlinx-coroutines-core:$VERSION"
        const val JDK8 = "org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:$VERSION"
        const val TEST = "org.jetbrains.kotlinx:kotlinx-coroutines-test:$VERSION"
    }

    object KtLint {
        const val VERSION = "1.1.1"
    }

    object Ktor {
        private const val VERSION = "2.3.8"

        const val IO = "io.ktor:ktor-io-jvm:$VERSION"
    }

    object KotlinX {
        object Io {
            const val VERSION = "0.3.1"

            const val CORE = "org.jetbrains.kotlinx:kotlinx-io-core:$VERSION"
        }
    }
}
