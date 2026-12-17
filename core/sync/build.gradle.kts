plugins {
    alias(mihonx.plugins.kotlin.multiplatform)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.metro)
}

kotlin {
    android {
        namespace = "mihon.core.sync"

        withHostTest { }
    }

    compilerOptions {
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.core.common)
            implementation(projects.core.metro)
            implementation(projects.core.backup)
            implementation(projects.domain)

            implementation(libs.metro.runtime)
            implementation(libs.bundles.serialization)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.okio)
        }

        jvmCommonMain.dependencies {
            implementation(libs.okhttp.core)
        }

        jvmTest.dependencies {
            implementation(projects.data)
            implementation(libs.bundles.test)
            implementation(libs.kotlinx.coroutines.test)
            runtimeOnly(libs.junit.platform.launcher)
        }
    }
}
