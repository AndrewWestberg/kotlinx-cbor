object TestDependencies {
    object Kotest {
        const val PROPERTY = "io.kotest:kotest-property:${Versions.KOTEST}"
        const val JUNIT5 = "io.kotest:kotest-runner-junit5:${Versions.KOTEST}"
    }

    object Kotlintest {
        const val CORE = "org.jetbrains.kotlin:kotlin-test:${Versions.KOTLIN_PLUGIN}"
    }

    object Junit {
        const val JUPITER = "org.junit.jupiter:junit-jupiter:${Versions.JUNIT}"
        const val LAUNCHER = "org.junit.platform:junit-platform-launcher:${Versions.JUNIT}"
    }

    object Google {
        const val TRUTH = "com.google.truth:truth:${Versions.TRUTH}"
    }
}
