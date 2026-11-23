object TestDependencies {
    object Kotest {
        const val PROPERTY = "io.kotest:kotest-property:${Versions.KOTEST}"
        const val JUNIT5 = "io.kotest:kotest-runner-junit5:${Versions.KOTEST}"
    }

    object Kotlintest {
        const val CORE = "org.jetbrains.kotlin:kotlin-test:${Versions.KOTLIN_TEST}"
    }

    object Junit {
        const val PARAMS = "org.junit.jupiter:junit-jupiter-params:${Versions.JUNIT}"
    }

    object Google {
        const val TRUTH = "com.google.truth:truth:${Versions.TRUTH}"
    }
}
